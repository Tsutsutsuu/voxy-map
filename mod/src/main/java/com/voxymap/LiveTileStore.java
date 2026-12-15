package com.voxymap;

import com.github.luben.zstd.Zstd;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Live 2D tile overlay fed by Voxy section change events.
 *
 * <p>This is intentionally independent of the global {@code Snapshot}: new sections can create or
 * update a tile even when their world coordinates are outside the current map rectangle, so edge
 * exploration no longer requires a full bounds rebuild. The base tile store still wins wherever it
 * has data; the live store only fills uncovered/outside tiles.</p>
 *
 * <p>Colours are currently a lightweight approximation (land/water palette, no hillshade or
 * contour). The data path and geometry are the important part; the existing colour pipeline can
 * later be reused for a higher-quality tile render.</p>
 */
public final class LiveTileStore {
    public static final int TILE_PIXELS = 256;
    public static final long TEXTURE_BYTES = (long) TILE_PIXELS * TILE_PIXELS * 4L;
    /**
     * How long a live-created tile may wait for its source fill / neighbour halo before it is
     * coloured with the clamped halo anyway (see {@link #liveTileDrawable}). Kept short: a blank
     * tile for 2s was visible on every cold zoomed-out open, and the later fill bumps the version
     * which recolours the tile anyway.
     */
    private static final long LIVE_PARTIAL_DRAW_GRACE_MS = 600L;
    private static final int CACHE_MAGIC = 0x56585431;
    /**
     * 11: the material palette gained fixed-colour spruce/birch leaf classes (and vine moved to the
     * foliage tint), so cached pixel slots from v10 would render the wrong leaf colours.
     * 12: {@link VoxyMerge} demotes enclosed water surfaces (water below the column's highest
     * solid) to dry land at the ceiling block, so cached pixels from v11 would still show cave
     * rivers through mountains.
     * 13: all-air section columns now lock a buried fine surface instead of letting a coarse LOD
     * mip raise the fallback height, so pixels cached from v12 still show shoreline columns at a
     * neighbouring hill's height.
     * 14: the palette went to 200 colours (v7 JSON) and the block->colour mapping was regenerated,
     * so cached pixel slots from v13 point at the wrong colours.
     * 15: palette v8 adds the dry-foliage tint class (leaf litter) and fixes surface-biome
     * attribution, so cached pixels from v14 would still show the wrong biome/leaf colour.
     * 16: a tile could be decoded while {@code id_mappings} did not yet contain a newly discovered
     * block state; its slot stayed 0 (FALLBACK grey) forever. Mappings are re-read on refresh, and
     * the old .vxt files must not be reused.
     * 18: source decoding is gated on the mapping scan and FALLBACK tiles are re-decoded after a
     * mapping reload, so a tile can no longer be saved with grey slot-0 pixels. Older files may
     * still contain them (they can never be recoloured away) and are rebuilt once.
     * 19: liquid ids are per dimension (Voxy assigns block-state ids per store, and the nether store
     * has no water entry at all). Tiles decoded while the previous dimension's id set was still
     * loaded — every nether/end tile of 0.6.2, plus overworld tiles from a session that started in
     * another dimension — have the wrong water surface, so they must be rebuilt once.
     * 20: the Nether surface rule changed (roof discard until a run of consecutive air blocks,
     * whole column scan instead of a per-section heuristic), so every caved-in / roof-height pixel
     * of the Nether has to be rebuilt. The overworld output is unchanged, but the version is shared.
     * 21: that air-run threshold was raised from 3 to 8 blocks, which moves many Nether surfaces, so
     * the v20 tiles have to be rebuilt once more.
     */
    /**
     * 22: the tile header now records the LOD cap and the palette version, because both change what
     * a cached pixel means (which section levels cover the tile / what the packed slot means).
     */
    private static final int CACHE_VERSION = 22;
    private static final ExecutorService CACHE_IO = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "voxymap-tile-cache");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private static final ExecutorService SEED_IO = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "voxymap-tile-seed");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    public static final class LiveTile {
        public final int tx, tz;
        public final long minWX, minWZ;
        public final long[] pixels;
        volatile int version;
        volatile int coloredVersion = -1;
        volatile int colorEpoch;
        volatile long colorDirtySinceMs;
        volatile long colorRetryAtMs;
        volatile int colorStyleHash;
        volatile boolean colorPending;
        volatile boolean liveDirty;
        volatile int seedEpoch = -1;
        /** true once the whole tile has been filled from cache/Voxy storage (not just live sections) */
        volatile boolean sourceFilled;
        /**
         * The source index was rebuilt after this tile was filled. The tile keeps its current pixels
         * and texture (so it never turns black), but the next visible pass re-queries storage and
         * lets {@link #fillMissing} replace coarser pixels with finer ones.
         */
        volatile boolean sourceStale;
        /** Source refresh requested for this tile (closed-map/live dirty): equal-LOD fills may win. */
        volatile boolean forceSourceReplace;
        /** section-key fingerprint of the source index when this tile was last filled. */
        volatile long sourceKeySig;
        /** first frame the draw loop asked for this tile (viewport latency measurement). */
        volatile long seenMs;
        /** first frame this tile produced a texture, i.e. actually appeared. */
        volatile long drawnMs;
        /** this colour pass had to clamp its 8px neighbour halo (seam needs a recolour). */
        volatile boolean haloMissing;
        /** true when this tile came from the complete .vxt cache (skip resync source scans) */
        volatile boolean fromCache;
        /** decoded pixels contain at least one unknown (FALLBACK slot 0) surface class. */
        volatile boolean usedFallbackSlots;
        /** how many times this tile was re-decoded after a mapping reload (loop guard). */
        volatile int fallbackStrikes;
        /** true when the on-disk .vxt file no longer reflects this tile's pixels */
        volatile boolean cacheDirty = true;
        volatile boolean cacheSaving;
        volatile int cacheSavedVersion = -1;
        volatile int textureSeedEpoch = -1;
        volatile int[] rgb;
        volatile boolean textureDirty = true;
        volatile long lastTextureFrame;
        volatile long lastAccessFrame;
        ResourceLocation texture;
        DynamicTexture dynamic;
        int textureEpoch = -1;
        /** highest non-water top in this tile; lets the global max shrink again after refinement */
        volatile int tileMaxLand = Integer.MIN_VALUE;
        volatile boolean tileMaxLandKnown;
        long borderHash;
        boolean borderHashKnown;
        /** wall-clock creation time: bounds how long a live-only tile may wait for its source fill */
        final long createdMs = System.currentTimeMillis();

        LiveTile(int tx, int tz, long minWX, long minWZ) {
            this(tx, tz, minWX, minWZ, new long[TILE_PIXELS * TILE_PIXELS]);
            java.util.Arrays.fill(pixels, VoxyMerge.LONG_EMPTY);
        }

        /** Takes ownership of an already decoded 256×256 pixel array (avoids a 512 KiB copy). */
        LiveTile(int tx, int tz, long minWX, long minWZ, long[] pixels) {
            this.tx = tx;
            this.tz = tz;
            this.minWX = minWX;
            this.minWZ = minWZ;
            this.pixels = pixels;
        }

        /** Releases only the GPU texture; pixels/rgb stay available for a cheap re-upload. */
        void releaseGpu() {
            Minecraft mc = Minecraft.getInstance();
            if (!mc.isSameThread()) {
                // dispose() can arrive on the map-data worker (world/dimension change with the map
                // still open); GL texture teardown has to happen on the render thread.
                mc.execute(this::releaseGpu);
                return;
            }
            try {
                if (dynamic != null) dynamic.close();
                if (texture != null) mc.getTextureManager().release(texture);
            } catch (Throwable ignored) {
            }
            texture = null;
            dynamic = null;
            textureEpoch = -1;
            textureDirty = true;
        }

        void dispose() {
            releaseGpu();
        }
    }

    private final long minWX, minWZ;
    private final int pixelBlocks;
    private final Path cacheDir;
    /** Process-wide store serial; see {@link #identity()}. */
    private static final AtomicInteger STORE_SERIAL = new AtomicInteger();
    private final int identity = STORE_SERIAL.incrementAndGet();
    private volatile long diskStatsAt;
    private volatile long diskStatsBytes;
    private volatile int diskStatsFiles;
    private final java.util.concurrent.atomic.AtomicInteger cacheSaves = new java.util.concurrent.atomic.AtomicInteger();
    /** false until the world's liquid-id table is known; dry (water-as-solid) tiles must not be cached. */
    private volatile boolean cacheReady;
    private final AtomicInteger cacheGeneration = new AtomicInteger();
    private volatile long[] seedPixels;
    private volatile int[] seedRgb;
    private volatile int seedWidth, seedHeight;
    private volatile long seedMinWX, seedMinWZ;
    private volatile int seedPixelBlocks = 1;
    private volatile int seedEpoch;
    private final Map<Long, LiveTile> tiles = new ConcurrentHashMap<>();
    private final java.util.Set<LiveTile> visibleTiles = new java.util.HashSet<>();
    private final java.util.Set<LiveTile> visibleTextures = new java.util.HashSet<>();
    private long textureFrame;
    /** wall clock of the last live section that actually changed pixels (debounce hint). */
    private volatile long lastLiveApplyMs;
    /**
     * Minimum interval between two live-driven recolours of the same tile. Set from the map screen
     * from the tile's on-screen size: a zoomed-out viewport shows hundreds of small tiles, so
     * repainting each of them as fast as a zoomed-in one would saturate the colour pool (the
     * dominant cost was cancelled/stale colour jobs, not the pixel data itself).
     */
    private volatile int liveRepaintIntervalMs = 800;
    private final AtomicLong sectionCount = new AtomicLong();
    private final AtomicInteger createdThisFrame = new AtomicInteger();
    private final AtomicInteger colorRequestsThisFrame = new AtomicInteger();
    private final AtomicInteger seedCreatesThisFrame = new AtomicInteger();
    private final AtomicInteger seedRefreshesThisFrame = new AtomicInteger();
    private final AtomicInteger seedRequestsThisFrame = new AtomicInteger();
    private final AtomicInteger sourceFillRequestsThisFrame = new AtomicInteger();
    private final Set<Long> seedPending = ConcurrentHashMap.newKeySet();
    private final Set<Long> sourcePending = ConcurrentHashMap.newKeySet();
    private final Set<Long> sourceEmpty = ConcurrentHashMap.newKeySet();
    /** upper bound on concurrent source tile loads (keeps the cold-start queue short). */
    private static final int MAX_CONCURRENT_SOURCE_LOADS = 48;
    /** Centre the backlog is ordered by, as tile indices (updated from the viewport hint). */
    private volatile int backlogCenterTx;
    private volatile int backlogCenterTz;
    /**
     * Tiles waiting for a free source slot, ordered by distance to the viewport centre.
     *
     * <p>This used to be a {@link java.util.LinkedHashSet} drained in submission order: after a pan
     * the previous viewport's tiles were still decoded before the ones on screen, which is what made
     * some visible tiles appear much later than their neighbours. The comparator reads the volatile
     * centre, so a pan only needs a rebuild ({@link #reprioritizeViewport}), not a cancel.</p>
     */
    private final java.util.PriorityQueue<Long> sourceBacklog =
            new java.util.PriorityQueue<>((a, b) -> Long.compare(backlogDistance(a), backlogDistance(b)));
    /** tiles sitting in {@link #sourceBacklog} (so getOrCreateSeed does not re-submit them). */
    private final Set<Long> sourceQueued = ConcurrentHashMap.newKeySet();
    /**
     * Transient source-decode failures. A null result used to blacklist the tile for up to a full
     * rescan (2 minutes), even when it came from a reopened DB or an index that had not caught up
     * yet; now the first attempts retry with a short backoff.
     */
    private final java.util.concurrent.ConcurrentHashMap<Long, Integer> sourceAttempts =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> sourceRetryAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_SOURCE_ATTEMPTS = 4;
    /**
     * Upper bound on queued source decodes. At the minimum map zoom a pb=1 viewport spans ~20k
     * tiles; queueing all of them turned a 36 s session into ~100 s of work. Beyond the cap the
     * farthest quarter is dropped (they are re-requested when they come back into view).
     */
    private static final int MAX_SOURCE_BACKLOG = 4096;
    private final AtomicInteger resetGeneration = new AtomicInteger();
    private final AtomicInteger sourceEpoch = new AtomicInteger();
    private final AtomicInteger cacheEpoch = new AtomicInteger();
    private volatile VoxyTileSource source;
    /**
     * Visible tile rectangle of the last drawn frame (render thread writes, live worker reads).
     * Live sections only create new tiles inside this rectangle + margin; everything else is
     * recorded as a dirty tile and loaded from source on demand when it scrolls into view.
     */
    private volatile int vpMinTx = Integer.MIN_VALUE;
    private volatile int vpMinTz = Integer.MIN_VALUE;
    private volatile int vpMaxTx = Integer.MIN_VALUE;
    private volatile int vpMaxTz = Integer.MIN_VALUE;
    /** tiles of margin kept alive around the viewport so panning does not immediately reload. */
    private static final int VIEWPORT_MARGIN_TILES = 2;
    private final AtomicInteger seedTileCount = new AtomicInteger();
    private final AtomicInteger liveOnlyTileCount = new AtomicInteger();
    private final AtomicInteger minTileX = new AtomicInteger(Integer.MAX_VALUE);
    private final AtomicInteger maxTileX = new AtomicInteger(Integer.MIN_VALUE);
    private final AtomicInteger minTileZ = new AtomicInteger(Integer.MAX_VALUE);
    private final AtomicInteger maxTileZ = new AtomicInteger(Integer.MIN_VALUE);
    /** highest known non-water terrain top, used by the land max-point colour ramp */
    private final AtomicInteger maxLandY = new AtomicInteger(Integer.MIN_VALUE);
    /** persisted highest land seen for this cache; avoids a full re-colour storm on every reopen */
    private volatile int persistedMaxLand = Integer.MIN_VALUE;
    private volatile long lastMaxPersistMs;
    private final AtomicInteger rampVersion = new AtomicInteger();
    private final AtomicInteger contentVersion = new AtomicInteger();
    /** Bumped only when tile pixels change; biome labels are keyed by this (not by evictions). */
    private final AtomicInteger biomeVersion = new AtomicInteger();
    private final AtomicInteger colorVersion = new AtomicInteger();
    /**
     * Bumped by every {@link #invalidateAllColors()}. It is part of the tile colour identity so a
     * recolour really produces a *new* hash: the 3D mesh stamp is derived from
     * {@code tile.colorStyleHash}, and an identical hash meant "nothing changed" even though the
     * colours had just been re-rendered (the contour overlay toggle inside the 3D view never
     * repainted because of this).
     */
    private final AtomicInteger colorSettingsEpoch = new AtomicInteger();
    private volatile long lastRampChangeMs;

    public LiveTileStore(long minWX, long minWZ, int pixelBlocks, Path cacheDir) {
        this.minWX = minWX;
        this.minWZ = minWZ;
        this.pixelBlocks = pixelBlocks;
        this.cacheDir = cacheDir;
        readPersistedMaxLand();
        if (cacheDir != null) CACHE_IO.submit(this::cleanupCache);
    }

    private void cleanupCache() {
        try {
            if (!Files.isDirectory(cacheDir)) return;
            java.util.List<Path> files = Files.list(cacheDir)
                    .filter(p -> p.getFileName().toString().endsWith(".vxt"))
                    .toList();
            final int maxFiles = 32768;
            final long maxBytes = Math.max(256L, VoxyMapConfig.DISK_CACHE_MAX_MB.get()) * 1024L * 1024L;
            long totalBytes = 0L;
            for (Path p : files) {
                try {
                    totalBytes += Files.size(p);
                } catch (Throwable ignored) {
                }
            }
            diskStatsFiles = files.size();
            diskStatsBytes = totalBytes;
            diskStatsAt = System.currentTimeMillis();
            if (files.size() <= maxFiles && totalBytes <= maxBytes) return;
            files.sort((a, b) -> {
                try {
                    return Long.compare(Files.getLastModifiedTime(a).toMillis(),
                            Files.getLastModifiedTime(b).toMillis());
                } catch (Throwable t) {
                    return 0;
                }
            });
            int count = files.size();
            for (Path file : files) {
                if (count <= maxFiles && totalBytes <= maxBytes) break;
                long key = cacheKeyOf(file.getFileName().toString());
                LiveTile resident = key == Long.MIN_VALUE ? null : tiles.get(key);
                if (resident != null) continue; // never evict a tile that is currently resident
                try {
                    long size = Files.size(file);
                    if (Files.deleteIfExists(file)) {
                        count--;
                        totalBytes -= size;
                    }
                } catch (Throwable ignored) {
                }
            }
            diskStatsFiles = count;
            diskStatsBytes = totalBytes;
            diskStatsAt = System.currentTimeMillis();
        } catch (Throwable ignored) {
        }
    }

    private static long cacheKeyOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0) return Long.MIN_VALUE;
        String base = name.substring(0, dot);
        int us = base.indexOf('_');
        if (us <= 0) return Long.MIN_VALUE;
        try {
            int tx = Integer.parseInt(base.substring(0, us));
            int tz = Integer.parseInt(base.substring(us + 1));
            return key(tx, tz);
        } catch (Throwable t) {
            return Long.MIN_VALUE;
        }
    }

    public long diskCacheBytes() {
        refreshDiskStats();
        return diskStatsBytes;
    }

    public int diskCacheFiles() {
        refreshDiskStats();
        return diskStatsFiles;
    }

    private void refreshDiskStats() {
        if (cacheDir == null || System.currentTimeMillis() - diskStatsAt < 5_000L) return;
        CACHE_IO.submit(this::cleanupCache);
    }

    public boolean matches(long minWX, long minWZ, int pixelBlocks) {
        return this.minWX == minWX && this.minWZ == minWZ && this.pixelBlocks == pixelBlocks;
    }

    public int pixelBlocks() {
        return pixelBlocks;
    }

    /**
     * Serial of this store instance, unique within the process.
     *
     * <p>The 3D mesh stamp is derived from per-tile versions, which restart at the same values in a
     * fresh store while the mesh keys (tile coordinates) stay the same: switching dimension would
     * otherwise let a mesh built from the previous dimension's pixels pass the "stamp unchanged"
     * check. Including this serial makes every store's meshes distinct.</p>
     */
    public int identity() {
        return identity;
    }

    /** Snapshot of all loaded tile pixels, used for tile-native biome overlay/labels/export. */
    public MapData.Snapshot buildSnapshot(java.util.Map<Integer, String> biomeNames) {
        if (!hasBounds()) return null;
        int minTx = minTileX(), maxTx = maxTileX();
        int minTz = minTileZ(), maxTz = maxTileZ();
        long wpx = (long) (maxTx - minTx + 1) * TILE_PIXELS;
        long hpx = (long) (maxTz - minTz + 1) * TILE_PIXELS;
        if (wpx <= 0 || hpx <= 0 || wpx > 16_384L || hpx > 16_384L
                || wpx * hpx > 32_000_000L) return null;
        int w = (int) wpx, h = (int) hpx;
        long minWX = tileMinWX(minTx), minWZ = tileMinWZ(minTz);
        long[] pixels = new long[w * h];
        java.util.Arrays.fill(pixels, VoxyMerge.LONG_EMPTY);
        for (LiveTile tile : tiles.values()) {
            int ox = (tile.tx - minTx) * TILE_PIXELS;
            int oz = (tile.tz - minTz) * TILE_PIXELS;
            if (ox < 0 || oz < 0 || ox + TILE_PIXELS > w || oz + TILE_PIXELS > h) continue;
            for (int z = 0; z < TILE_PIXELS; z++) {
                System.arraycopy(tile.pixels, z * TILE_PIXELS,
                        pixels, (oz + z) * w + ox, TILE_PIXELS);
            }
        }
        return new MapData.Snapshot(pixels, w, h, minWX, minWZ, pixelBlocks,
                biomeNames == null ? java.util.Map.of() : biomeNames, System.nanoTime());
    }

    /**
     * Whole-store biome map at a coarse, world-aligned resolution, for stable biome label anchors.
     *
     * <p>Labels must not move while the camera pans. The viewport fallback cannot guarantee that: a
     * biome region cut by the snapshot edge is treated as bordering there, and the "farthest from the
     * border" anchor then depends on where the viewport happened to clip. A full-resolution snapshot
     * of a real store is far too large for the label budget (a 13000x13000 map is 93 Mpx), so this
     * samples every {@code stride} blocks on a grid anchored to world coordinates: the same stored
     * data always yields the same anchors, and panning without new data does not rebuild at all.</p>
     *
     * @param strideBlocks blocks per coarse pixel, or 0 to pick the coarsest grid that fits the budget
     */
    public MapData.Snapshot buildCoarseBiomeSnapshot(int strideBlocks,
                                                     java.util.Map<Integer, String> biomeNames) {
        if (!hasBounds()) return null;
        int minTx = minTileX(), maxTx = maxTileX(), minTz = minTileZ(), maxTz = maxTileZ();
        long wx1 = tileMinWX(maxTx) + TILE_PIXELS;
        long wz1 = tileMinWZ(maxTz) + TILE_PIXELS;
        long wxStart = tileMinWX(minTx), wzStart = tileMinWZ(minTz);
        int stride = strideBlocks > 0 ? Math.min(64, strideBlocks) : 0;
        int w = 0, h = 0;
        long originX = 0, originZ = 0;
        for (int candidate : (stride > 0 ? new int[]{stride} : new int[]{4, 8, 16, 32, 64})) {
            long ox = Math.floorDiv(wxStart, candidate) * (long) candidate;
            long oz = Math.floorDiv(wzStart, candidate) * (long) candidate;
            int cw = (int) ((wx1 - ox + candidate - 1) / candidate);
            int ch = (int) ((wz1 - oz + candidate - 1) / candidate);
            if (cw > 0 && ch > 0 && cw <= 4096 && ch <= 4096 && (long) cw * ch <= 2_000_000L) {
                stride = candidate;
                originX = ox;
                originZ = oz;
                w = cw;
                h = ch;
                break;
            }
            if (stride > 0) break;
        }
        if (stride <= 0 || w <= 0 || h <= 0) return null;
        long[] pixels = new long[w * h];
        java.util.Arrays.fill(pixels, VoxyMerge.LONG_EMPTY);
        for (int cz = 0; cz < h; cz++) {
            long wz = originZ + (long) cz * stride + stride / 2;
            int tz = (int) Math.floorDiv(wz, TILE_PIXELS);
            int lz = (int) (wz - (long) tz * TILE_PIXELS);
            for (int cx = 0; cx < w; cx++) {
                long wx = originX + (long) cx * stride + stride / 2;
                int tx = (int) Math.floorDiv(wx, TILE_PIXELS);
                LiveTile tile = tiles.get(key(tx, tz));
                if (tile == null || tile.pixels == null) continue;
                int lx = (int) (wx - (long) tx * TILE_PIXELS);
                long packed = tile.pixels[lz * TILE_PIXELS + lx];
                if (packed == VoxyMerge.LONG_EMPTY || packed == VoxyMerge.EMPTY_COLUMN) continue;
                // only the biome id matters for label placement
                pixels[cz * w + cx] = packed & (0x1FFL << 53);
            }
        }
        return new MapData.Snapshot(pixels, w, h, originX, originZ, stride,
                biomeNames == null ? java.util.Map.of() : biomeNames, System.nanoTime());
    }
    /** Snapshot of a viewport-sized map-pixel rectangle (used by the 2D biome overlay). */
    public MapData.Snapshot buildSnapshotRegion(int centerPxX, int centerPzX, int halfW, int halfH,
                                                java.util.Map<Integer, String> biomeNames) {
        int w = halfW * 2;
        int h = halfH * 2;
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096 || (long) w * h > 10_000_000L) return null;
        int minPxX = centerPxX - halfW;
        int minPzX = centerPzX - halfH;
        long[] pixels = new long[w * h];
        java.util.Arrays.fill(pixels, VoxyMerge.LONG_EMPTY);
        for (LiveTile tile : tiles.values()) {
            int tilePxX = (int) Math.floorDiv(tile.minWX, pixelBlocks);
            int tilePzX = (int) Math.floorDiv(tile.minWZ, pixelBlocks);
            int ox = tilePxX - minPxX;
            int oz = tilePzX - minPzX;
            int sx0 = Math.max(0, -ox);
            int sz0 = Math.max(0, -oz);
            int sx1 = Math.min(TILE_PIXELS, w - ox);
            int sz1 = Math.min(TILE_PIXELS, h - oz);
            if (sx0 >= sx1 || sz0 >= sz1) continue;
            for (int z = sz0; z < sz1; z++) {
                System.arraycopy(tile.pixels, z * TILE_PIXELS + sx0,
                        pixels, (oz + z) * w + ox + sx0, sx1 - sx0);
            }
        }
        long minWX = (long) minPxX * pixelBlocks;
        long minWZ = (long) minPzX * pixelBlocks;
        return new MapData.Snapshot(pixels, w, h, minWX, minWZ, pixelBlocks,
                biomeNames == null ? java.util.Map.of() : biomeNames, System.nanoTime());
    }

    /** Read-only view used by the PNG exporter. */
    public java.util.Collection<LiveTile> tilesView() {
        return java.util.List.copyOf(tiles.values());
    }

    public long pixelBytesEstimate() {
        return (long) tiles.size() * TILE_PIXELS * TILE_PIXELS * Long.BYTES;
    }

    public long rgbBytesEstimate() {
        long n = 0;
        for (LiveTile t : tiles.values()) if (t.rgb != null) n++;
        return n * TILE_PIXELS * TILE_PIXELS * Integer.BYTES;
    }

    public int textureCount() {
        int n = 0;
        for (LiveTile t : tiles.values()) if (t.texture != null) n++;
        return n;
    }

    public int sourceIndexTiles() {
        VoxyTileSource src = source;
        return src == null ? 0 : src.indexedTileCount();
    }

    /** Invalidates every tile colour/texture after a style or display-option change. */
    public void invalidateAllColors() {
        MapPerf.INSTANCE.colorInvalidations.increment();
        for (LiveTile tile : tiles.values()) {
            tile.liveDirty = true;
            tile.colorPending = false;
            tile.coloredVersion = -1;
            tile.colorStyleHash = 0;
            tile.textureDirty = true;
            tile.textureEpoch = -1;
        }
        colorRequestsThisFrame.set(0);
        colorSettingsEpoch.incrementAndGet();
        colorVersion.incrementAndGet();
    }

    /** Drops every tile so the next frame rebuilds them from cache/Voxy storage (manual refresh). */
    public void dropAllTiles() {
        dropAllTiles(true);
    }

    /** @param persistLive write live-only tiles to disk before dropping (false while invalidating) */
    public void dropAllTiles(boolean persistLive) {
        resetGeneration.incrementAndGet();
        for (LiveTile tile : tiles.values()) {
            if (persistLive && tile.seedEpoch < 0) scheduleSave(tile);
            tile.dispose();
        }
        tiles.clear();
        seedTileCount.set(0);
        liveOnlyTileCount.set(0);
        sourceEmpty.clear();
        sourceAttempts.clear();
        sourceRetryAt.clear();
        seedPending.clear();
        sourcePending.clear();
        synchronized (sourceBacklog) {
            sourceBacklog.clear();
        }
        sourceQueued.clear();
        cacheEpoch.incrementAndGet();
        maxLandY.set(persistedMaxLand);
        rampVersion.incrementAndGet();
        contentVersion.incrementAndGet();
        biomeVersion.incrementAndGet();
        lastRampChangeMs = System.currentTimeMillis();
        minTileX.set(Integer.MAX_VALUE);
        maxTileX.set(Integer.MIN_VALUE);
        minTileZ.set(Integer.MAX_VALUE);
        maxTileZ.set(Integer.MIN_VALUE);
    }

    /** Deletes this tile store's on-disk cache (used when the liquid-id table was not ready yet). */
    public void clearCacheFiles() {
        cacheGeneration.incrementAndGet(); // queued writes from the dry phase must be ignored
        if (cacheDir == null) return;
        try {
            if (!Files.isDirectory(cacheDir)) return;
            try (java.util.stream.Stream<Path> files = Files.list(cacheDir)) {
                files.filter(p -> p.getFileName().toString().endsWith(".vxt"))
                        .forEach(p -> {
                            try {
                                Files.deleteIfExists(p);
                            } catch (Throwable ignored) {
                            }
                        });
            }
        } catch (Throwable ignored) {
        }
    }

    private void scheduleSave(LiveTile tile) {
        if (cacheDir == null || !cacheReady || tile.seedEpoch >= 0 || !tile.cacheDirty
                || !tile.sourceFilled || tile.cacheSaving || tile.usedFallbackSlots) return;
        final int generation = cacheGeneration.get();
        tile.cacheSaving = true;
        if (TileTrace.enabled()) TileTrace.stage(tile.tx, tile.tz, "cache_save_queue", "gen=" + generation);
        CACHE_IO.submit(() -> {
            try {
                if (generation == cacheGeneration.get()) saveCached(tile);
            } finally {
                tile.cacheSaving = false;
            }
        });
    }

    /** Persist all dirty resident tiles (map close / world change). */
    public void persistDirtyTiles() {
        for (LiveTile tile : tiles.values()) {
            if (tile.seedEpoch < 0 && tile.sourceFilled && tile.cacheDirty) scheduleSave(tile);
        }
    }

    /** Background incremental persistence; spread writes instead of one burst on close. */
    public void persistDirtyTiles(int maxWrites) {
        int writes = 0;
        for (LiveTile tile : tiles.values()) {
            if (writes >= maxWrites) return;
            if (tile.seedEpoch < 0 && tile.sourceFilled && tile.cacheDirty && !tile.cacheSaving) {
                scheduleSave(tile);
                writes++;
            }
        }
    }

    public long minWX() {
        return minWX;
    }

    public long minWZ() {
        return minWZ;
    }

    public int tileCount() {
        return tiles.size();
    }

    public int seedTileCount() {
        return seedTileCount.get();
    }

    public int liveOnlyTileCount() {
        return liveOnlyTileCount.get();
    }

    public boolean hasBounds() {
        return minTileX.get() != Integer.MAX_VALUE;
    }

    public int minTileX() {
        return minTileX.get();
    }

    public int maxTileX() {
        return maxTileX.get();
    }

    public int minTileZ() {
        return minTileZ.get();
    }

    public int maxTileZ() {
        return maxTileZ.get();
    }

    private void markBounds(int tx, int tz) {
        MapPerf.INSTANCE.tileObjects.increment();
        minTileX.accumulateAndGet(tx, Math::min);
        maxTileX.accumulateAndGet(tx, Math::max);
        minTileZ.accumulateAndGet(tz, Math::min);
        maxTileZ.accumulateAndGet(tz, Math::max);
    }

    /**
     * A tile's colour job uses an 8px halo from its neighbours (hillshade, contours, water depth).
     * When a neighbour appears or changes, the tile must be coloured again or it keeps a visible
     * contour/edge frame along the tile boundary.
     */
    private void invalidateNeighborColors(int tx, int tz) {
        LiveTile changed = tiles.get(key(tx, tz));
        if (changed != null) {
            // A live/source update that only touches interior pixels cannot affect a neighbour's
            // 8px halo. Repeated interior updates at the viewport edge used to recolour the same
            // border tiles forever; hash the actual four edges and skip unchanged halos.
            long hash = borderHash(changed.pixels);
            if (changed.borderHashKnown && changed.borderHash == hash) return;
            changed.borderHash = hash;
            changed.borderHashKnown = true;
        }
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                LiveTile t = tiles.get(key(tx + dx, tz + dz));
                if (t == null || t.seedEpoch >= 0) continue;
                // If the neighbour has not started colouring yet, its first colour pass will
                // already include this tile's halo. Queueing a recolour here only created a storm
                // of full colour jobs during initial tile loading.
                if (t.coloredVersion < 0 && !t.colorPending) continue;
                t.liveDirty = true;
                t.coloredVersion = -1;
                t.colorEpoch++;
                t.colorDirtySinceMs = System.currentTimeMillis();
                if (t.haloMissing) {
                    // Its seam was computed from a clamped halo: re-colour on the next frame, the
                    // throttled delay (300 ms .. 10 s) is what made the seam linger visibly.
                    t.colorRetryAtMs = 0L;
                } else if (t.colorRetryAtMs == 0L) {
                    t.colorRetryAtMs = t.colorDirtySinceMs + liveRepaintDelayMs();
                }
                // Do not clear colorPending: a job is already in flight. Clearing it queued another
                // full colour job for the same tile on every neighbour arrival (the 26s backlog).
                t.textureDirty = true;
            }
        }
    }

    private static long borderHash(long[] pixels) {
        long h = 1125899906842597L;
        int last = (TILE_PIXELS - 1) * TILE_PIXELS;
        for (int i = 0; i < TILE_PIXELS; i++) {
            h = h * 31 + pixels[i];
            h = h * 31 + pixels[last + i];
        }
        for (int y = 0; y < TILE_PIXELS; y++) {
            h = h * 31 + pixels[y * TILE_PIXELS];
            h = h * 31 + pixels[y * TILE_PIXELS + TILE_PIXELS - 1];
        }
        return h;
    }

    public long sectionCount() {
        return sectionCount.get();
    }

    public void setSource(VoxyTileSource source) {
        this.source = source;
    }

    public void setCacheReady(boolean ready) {
        this.cacheReady = ready;
    }

    /** Highest known dry-land top; sea is returned when no land has been loaded yet. */
    public int maxLandTop(int sea) {
        int v = maxLandY.get();
        return v == Integer.MIN_VALUE ? sea : v;
    }

    public int rampVersion() {
        return rampVersion.get();
    }

    /** Increments whenever terrain pixels change; biome overlay/labels rebuild on this cheaply. */
    public int contentVersion() {
        return contentVersion.get();
    }

    /**
     * Bumped only when tile pixels change (new sections, source/target fills, cache loads). Biome
     * label sets are keyed by this instead of {@link #contentVersion()} so evictions and recolours
     * cannot trigger whole-label rebuilds.
     */
    public int biomeVersion() {
        return biomeVersion.get();
    }

    public int colorVersion() {
        return colorVersion.get();
    }

    public long lastRampChangeMs() {
        return lastRampChangeMs;
    }

    private static int landTopOfPacked(long packed) {
        if (packed == VoxyMerge.LONG_EMPTY) return Integer.MIN_VALUE;
        if ((packed & (1L << 52)) != 0) return Integer.MIN_VALUE;
        int top = (int) ((packed >>> 24) & 0xFFFF) - 32768;
        int floor = (int) (packed & 0xFFFF) - 32768;
        if (top == VoxyMerge.NO_TOP) top = floor;
        if (top == VoxyMerge.NO_TOP || top == VoxyMerge.NO_SOLID) return Integer.MIN_VALUE;
        return top;
    }

    private void observeTile(LiveTile tile) {
        if (tile == null) return;
        if (tile.tileMaxLandKnown) {
            if (tile.tileMaxLand > maxLandY.get()) {
                maxLandY.set(tile.tileMaxLand);
                if (tile.tileMaxLand > persistedMaxLand) {
                    persistedMaxLand = tile.tileMaxLand;
                    persistMaxLand();
                }
                rampVersion.incrementAndGet();
                lastRampChangeMs = System.currentTimeMillis();
            }
            return;
        }
        int max = Integer.MIN_VALUE;
        for (long packed : tile.pixels) {
            int top = landTopOfPacked(packed);
            if (top > max) max = top;
        }
        if (max == tile.tileMaxLand) {
            tile.tileMaxLandKnown = true;
            return;
        }
        tile.tileMaxLand = max;
        tile.tileMaxLandKnown = true;
        refreshGlobalLandMax();
    }

    /** Recompute the global maximum from per-tile maxima; cheap (tile count, not pixel count). */
    private synchronized void refreshGlobalLandMax() {
        int max = Integer.MIN_VALUE;
        for (LiveTile tile : tiles.values()) {
            int v = tile.tileMaxLand;
            if (v > max) max = v;
        }
        // The persisted maximum is a floor: while a large world is being reloaded tile-by-tile,
        // the ramp must not shrink (and later expand), which would recolour every tile repeatedly.
        if (persistedMaxLand > max) max = persistedMaxLand;
        if (max == maxLandY.get()) return;
        maxLandY.set(max);
        if (max > persistedMaxLand) {
            persistedMaxLand = max;
            long now = System.currentTimeMillis();
            if (now - lastMaxPersistMs > 2_000L) {
                lastMaxPersistMs = now;
                persistMaxLand();
            }
        }
        rampVersion.incrementAndGet();
        lastRampChangeMs = System.currentTimeMillis();
    }

    private Path maxLandFile() {
        return cacheDir == null ? null : cacheDir.resolve("max-land.txt");
    }

    private void readPersistedMaxLand() {
        Path file = maxLandFile();
        if (file == null || !Files.isRegularFile(file)) return;
        try {
            int v = Integer.parseInt(Files.readString(file).trim());
            if (v > -3000 && v < 4096) {
                persistedMaxLand = v;
                maxLandY.set(v);
            }
        } catch (Throwable ignored) {
        }
    }

    private void persistMaxLand() {
        Path file = maxLandFile();
        if (file == null) return;
        final int value = persistedMaxLand;
        lastMaxPersistMs = System.currentTimeMillis();
        CACHE_IO.submit(() -> {
            try {
                Files.createDirectories(cacheDir);
                Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(tmp, Integer.toString(value));
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable ignored) {
            }
        });
    }

    /** Flush the small metadata sidecar on map close. */
    public void persistMetadata() {
        persistMaxLand();
    }

    /**
     * Rebuilds the lazy source's section index (manual refresh, SeedGen resync).
     *
     * <p>The negative "this tile has no source data" set is produced by the old index, so it must
     * be dropped together with it: a tile that was empty when the index was built may well have
     * real sections by the time the new index is scanned (new worlds / SeedGen). Without this the
     * map stayed permanently black outside the first snapshot even after a successful rescan.</p>
     */
    public void invalidateSourceIndex() {
        sourceEpoch.incrementAndGet();
        sourcePending.clear();
        sourceEmpty.clear();
        sourceAttempts.clear();
        sourceRetryAt.clear();
        VoxyTileSource src = source;
        if (src != null) src.invalidateIndex();
    }

    /** Duration of the last source index scan in milliseconds (0 when it came from the disk cache). */
    public long sourceIndexScanMs() {
        VoxyTileSource src = source;
        return src == null ? 0L : src.lastIndexScanNanos() / 1_000_000L;
    }

    /** Cancel decode work for a viewport that is no longer relevant. */
    public void cancelPendingSourceRequests() {
        sourceEpoch.incrementAndGet();
        VoxyTileSource src = source;
        if (src != null) src.cancelPending();
        sourcePending.clear();
        synchronized (sourceBacklog) {
            sourceBacklog.clear();
        }
        sourceQueued.clear();
        cacheEpoch.incrementAndGet();
        seedPending.clear();
    }

    /**
     * Soft counterpart of {@link #markAllSourceUnfilled()}: marks tiles whose section-key set
     * actually changed (or that were explicitly marked) as stale, WITHOUT cancelling in-flight
     * decodes, clearing negative caches wholesale or bumping the request generations.
     *
     * <p>Used after a cheap DB reopen: most tiles are unchanged, so skipping them removes the
     * "every visible tile is re-decoded after every rescan" churn that dominated first-open time.</p>
     */
    public void markAllSourceStale() {
        markAllSourceStale(false);
    }

    /** True when the decoded tile still contains columns whose surface class was unknown (slot 0). */
    private static boolean pixelsHaveFallback(long[] pixels) {
        for (long p : pixels) {
            if (p == VoxyMerge.LONG_EMPTY || p == VoxyMerge.EMPTY_COLUMN) continue;
            if (((p >>> 40) & SurfaceClassTable.SLOT_MASK) == 0) return true;
        }
        return false;
    }

    /** Resident tiles that currently hold FALLBACK (unknown surface class) pixels. */
    public int fallbackTileCount() {
        int n = 0;
        for (LiveTile tile : tiles.values()) {
            if (tile.usedFallbackSlots) n++;
        }
        return n;
    }

    /** FALLBACK tiles that were on screen in the last frame (the ones a screenshot can show). */
    public int fallbackVisibleTileCount() {
        int n = 0;
        // visibleTextures, not visibleTiles: the latter now also pins tiles the draw loop touched
        // before they could be coloured, and those cannot show FALLBACK pixels in a screenshot.
        for (LiveTile tile : visibleTextures) {
            if (tile.usedFallbackSlots) n++;
        }
        return n;
    }

    /**
     * Re-decodes tiles whose pixels were baked with an unknown surface class while the mapping
     * table was stale. Each tile gets at most two attempts: if the refreshed table still does not
     * know the block state (genuinely new/removed states), the tile stays as-is instead of looping.
     */
    public void markFallbackTilesForRefresh() {
        int marked = 0;
        for (LiveTile tile : tiles.values()) {
            if (!tile.usedFallbackSlots || tile.fallbackStrikes >= 2) continue;
            tile.fallbackStrikes++;
            tile.sourceStale = true;
            tile.forceSourceReplace = true;
            if (tile.rgb == null) tile.sourceFilled = false;
            marked++;
        }
        if (marked > 0) {
            sourceEmpty.clear();
        sourceAttempts.clear();
        sourceRetryAt.clear();
            MapPerf.INSTANCE.fallbackReloads.increment();
        }
    }

    /**
     * @param forceAll when true every tile is re-queried (full index rebuild); otherwise only tiles
     *                 whose section-key set changed, which keeps periodic snapshot refreshes cheap.
     */
    public void markAllSourceStale(boolean forceAll) {
        VoxyTileSource src = source;
        for (LiveTile tile : tiles.values()) {
            long sig = src == null ? 0L : src.tileKeySignature(tile.tx, tile.tz);
            if (!forceAll && tile.fromCache && tile.sourceKeySig == 0L) {
                // Cached before the index was usable: adopt the current signature. The pixels are a
                // complete field, and real closed-map changes are covered by the dirty-tile list.
                tile.sourceKeySig = sig;
                continue;
            }
            if (!forceAll && !tile.sourceStale && sig == tile.sourceKeySig) continue;
            tile.sourceStale = true;
            if (tile.rgb == null) tile.sourceFilled = false;
        }
        // Negative results are only a cache hint; a tile that was empty when first probed may have
        // data now (new world / SeedGen). Dropping them is cheap and lets the next visible frame
        // re-probe instead of freezing the map edge.
        sourceEmpty.clear();
        sourceAttempts.clear();
        sourceRetryAt.clear();
    }

    /**
     * Marks the resident tiles a section covers for a source re-fill. Used for the Nether, where a
     * live section cannot be applied to pixels on its own (the roof rule needs the whole column).
     */
    private void markSectionTilesForRefresh(long sectionKey) {
        int lvl = (int) ((sectionKey >>> 60) & 0xF);
        int scale = 1 << lvl;
        int sx = (int) ((sectionKey << 36) >> 40);
        int sz = (int) ((sectionKey << 12) >> 40);
        long wx0 = (long) sx * 32 * scale;
        long wz0 = (long) sz * 32 * scale;
        int px0 = (int) Math.floorDiv(wx0 - minWX, pixelBlocks);
        int px1 = (int) Math.floorDiv(wx0 + 32L * scale - 1 - minWX, pixelBlocks);
        int pz0 = (int) Math.floorDiv(wz0 - minWZ, pixelBlocks);
        int pz1 = (int) Math.floorDiv(wz0 + 32L * scale - 1 - minWZ, pixelBlocks);
        for (int pz = pz0; pz <= pz1; pz++) {
            int tz = Math.floorDiv(pz, TILE_PIXELS);
            for (int px = px0; px <= px1; px++) {
                int tx = Math.floorDiv(px, TILE_PIXELS);
                LiveTile tile = tiles.get(key(tx, tz));
                if (tile == null) continue;
                tile.sourceStale = true;
                tile.forceSourceReplace = true;
                if (tile.rgb == null) tile.sourceFilled = false;
            }
        }
        // a freshly written section can turn a previously empty tile into a real one
        sourceEmpty.clear();
        sourceAttempts.clear();
        sourceRetryAt.clear();
    }
    /** Cheap snapshot refresh: new writes become readable, the index (and its disk cache) is kept. */
    public void reopenSourceDb() {
        VoxyTileSource src = source;
        if (src != null) src.reopenDb();
    }

    /** True when the index restored from disk no longer matches the database signature. */
    public boolean sourceIndexFromStaleCache() {
        VoxyTileSource src = source;
        return src != null && src.indexFromStaleCache();
    }

    /** One-shot: the source asks for a full rescan (live-key dedupe cap reached). */
    public boolean consumeSourceRescanRequest() {
        VoxyTileSource src = source;
        return src != null && src.consumeRescanRequest();
    }

    /** One-shot: a background index scan swapped in a new index and tiles should re-query. */
    public boolean consumeIndexSwapped() {
        VoxyTileSource src = source;
        return src != null && src.consumeIndexSwapped();
    }

    /** Squared tile distance from the backlog centre; used as the decode priority. */
    private long backlogDistance(long key) {
        long dx = (int) (key >> 32) - backlogCenterTx;
        long dz = (int) key - backlogCenterTz;
        return dx * dx + dz * dz;
    }

    /** Records "first frame this tile was actually drawn" for the visibility-latency histogram. */
    public void markTileDrawn(LiveTile tile) {
        if (tile == null || tile.drawnMs != 0L) return;
        tile.drawnMs = System.currentTimeMillis();
        if (tile.seenMs != 0L) MapPerf.INSTANCE.tileLatency.record(tile.drawnMs - tile.seenMs);
    }

    /** Keeps the queued set bounded: drops the farthest quarter, keeps the nearest to the centre. */
    private void trimBacklogLocked() {
        int keep = MAX_SOURCE_BACKLOG * 3 / 4;
        java.util.ArrayList<Long> sorted = new java.util.ArrayList<>(sourceBacklog);
        sorted.sort((a, b) -> Long.compare(backlogDistance(a), backlogDistance(b)));
        sourceBacklog.clear();
        for (int i = 0; i < keep && i < sorted.size(); i++) sourceBacklog.add(sorted.get(i));
        for (int i = keep; i < sorted.size(); i++) sourceQueued.remove(sorted.get(i));
        if (TileTrace.enabled()) {
            TileTrace.stage(-1, -1, "src_backlog_trim", "kept=" + sourceBacklog.size()
                    + " dropped=" + Math.max(0, sorted.size() - keep));
        }
    }

    /**
     * Re-orders the pending decode backlog for a new viewport centre and drops entries that are no
     * longer on screen.
     *
     * <p>A pan does not change the tile grid, so an in-flight decode is still worth finishing (its
     * pixels are viewport-independent). Only the queue order is stale, and it is cheap to rebuild.
     * Zooming does change the grid, and that still goes through
     * {@link #cancelPendingSourceRequests()}.</p>
     */
    public void reprioritizeViewport(int cx, int cz) {
        backlogCenterTx = cx;
        backlogCenterTz = cz;
        synchronized (sourceBacklog) {
            if (sourceBacklog.size() < 2) return;
            java.util.ArrayList<Long> keep = new java.util.ArrayList<>(sourceBacklog.size());
            for (Long key : sourceBacklog) {
                int tx = (int) (key >> 32);
                int tz = (int) key.longValue();
                if (liveTileInViewport(tx, tz)) {
                    keep.add(key);
                } else {
                    sourceQueued.remove(key);
                }
            }
            sourceBacklog.clear();
            sourceBacklog.addAll(keep);   // re-heapify against the new centre
            if (TileTrace.enabled()) {
                TileTrace.stage(-1, -1, "src_backlog_reorder", "kept=" + keep.size());
            }
        }
    }

    /** Starts queued source loads while there is room, nearest to the viewport centre first. */
    private void drainSourceBacklog() {
        while (true) {
            long tileKey;
            synchronized (sourceBacklog) {
                if (sourceBacklog.isEmpty() || sourcePending.size() >= MAX_CONCURRENT_SOURCE_LOADS) return;
                tileKey = sourceBacklog.poll();
            }
            int tx = (int) (tileKey >> 32);
            int tz = (int) tileKey;
            sourceQueued.remove(tileKey);
            if (!liveTileInViewport(tx, tz)) {
                if (TileTrace.enabled()) TileTrace.stage(tx, tz, "src_backlog_drop", "out-of-view");
                continue;
            }
            requestSourceTile(tx, tz, tileKey);
        }
    }

    /** Recolour throttle for live updates; the map screen scales it with the on-screen tile size. */
    public void setLiveRepaintIntervalMs(int value) {
        liveRepaintIntervalMs = Math.max(200, Math.min(10_000, value));
    }

    public int liveRepaintIntervalMs() {
        return liveRepaintIntervalMs;
    }

    /** Retry delay for a live-driven invalidation right now (short when no stream is active). */
    private long liveRepaintDelayMs() {
        return System.currentTimeMillis() - lastLiveApplyMs < 1_500L ? liveRepaintIntervalMs : 300L;
    }

    /** Visible tile rectangle of the last drawn frame; limits live-tile creation to the viewport. */
    public void setViewportHint(int minTx, int minTz, int maxTx, int maxTz) {
        vpMinTx = minTx;
        vpMinTz = minTz;
        vpMaxTx = maxTx;
        vpMaxTz = maxTz;
        backlogCenterTx = (minTx + maxTx) / 2;
        backlogCenterTz = (minTz + maxTz) / 2;
    }

    public void clearViewportHint() {
        vpMinTx = Integer.MIN_VALUE;
        vpMinTz = Integer.MIN_VALUE;
        vpMaxTx = Integer.MIN_VALUE;
        vpMaxTz = Integer.MIN_VALUE;
    }

    private boolean liveTileInViewport(int tx, int tz) {
        int minTx = vpMinTx;
        if (minTx == Integer.MIN_VALUE) return true; // first frame not drawn yet: do not lose data
        int margin = VIEWPORT_MARGIN_TILES;
        return tx >= minTx - margin && tx <= vpMaxTx + margin
                && tz >= vpMinTz - margin && tz <= vpMaxTz + margin;
    }

    /** Lets the next visible pass re-query storage and replace any coarse LOD pixels. */
    public void markAllSourceUnfilled() {
        // Cancel/forget in-flight source requests from the old index. Without this, a request
        // started before the rescan can finish with coarse pixels and set sourceFilled=true, so
        // the fresh index is never queried for the tile.
        resetGeneration.incrementAndGet();
        sourceEpoch.incrementAndGet();
        cacheEpoch.incrementAndGet();
        VoxyTileSource src = source;
        if (src != null) src.cancelPending();
        sourcePending.clear();
        seedPending.clear();
        // The index the negatives came from is being replaced: a tile that had no sections then may
        // have them now, so negative results must be re-probed instead of freezing the map edge.
        sourceEmpty.clear();
        sourceAttempts.clear();
        sourceRetryAt.clear();
        for (LiveTile tile : tiles.values()) {
            if (tile.fromCache) continue;
            // Keep sourceFilled and the current rgb/texture: a tile that is already on screen must
            // stay drawable while the new index is scanned. sourceStale makes the next visible pass
            // re-query storage, so a coarse tile refined by the new index is replaced in place
            // instead of staying coarse until a manual refresh.
            tile.sourceStale = true;
            if (tile.rgb == null) tile.sourceFilled = false;
        }
    }

    /**
     * Marks only the given tiles for a source re-query. Used by the closed-map dirty set: unlike
     * {@link #markAllSourceUnfilled()} this does not touch unrelated tiles or the .vxt cache.
     */
    public void markTilesForSourceRefresh(Long[] tileKeys) {
        for (Long tileKey : tileKeys) {
            if (tileKey == null) continue;
            LiveTile tile = tiles.get(tileKey);
            if (tile == null) continue; // not resident yet: the next source request uses the new index
            tile.sourceStale = true;
            tile.forceSourceReplace = true;
        }
    }

    private void requestSourceTile(int tx, int tz, long key) {
        VoxyTileSource src = source;
        if (src == null || sourcePending.contains(key) || sourceEmpty.contains(key)) return;
        // A previous attempt failed without proving the tile empty; wait for its backoff to pass.
        Long notBefore = sourceRetryAt.get(key);
        if (notBefore != null && System.currentTimeMillis() < notBefore) return;
        // Never decode before the id_mappings surface-class table exists: the decoded pixel would
        // bake slot 0 (FALLBACK grey) and only a full re-decode could repair it. The caller retries
        // on the next frame; the mapping scan normally takes well under a second.
        if (!MapData.INSTANCE.isTileDecodeReady()) return;
        if (!src.hasTileData(tx, tz)) {
            if (TileTrace.enabled()) TileTrace.stage(tx, tz, "src_known_empty", "index-no-section");
            sourceEmpty.add(key);
            return;
        }
        if (sourcePending.size() >= MAX_CONCURRENT_SOURCE_LOADS) {
            // Bounded ingestion: a zoomed-out cold viewport needs hundreds of tiles. Queueing them
            // all at once made every decode wait seconds in src_queue; the backlog is drained in
            // the submission order (centre-out from the draw loop).
            if (!sourceQueued.add(key)) return;
            synchronized (sourceBacklog) {
                sourceBacklog.add(key);
                if (sourceBacklog.size() > MAX_SOURCE_BACKLOG) trimBacklogLocked();
            }
            return;
        }
        sourcePending.add(key);
        final long srcStartNs = System.nanoTime();
        if (TileTrace.enabled()) TileTrace.stage(tx, tz, "src_request", "reason=cache-miss");
        final int generation = resetGeneration.get();
        final int epochAtRequest = sourceEpoch.get();
        MapPerf.INSTANCE.sourceRequests.increment();
        src.request(tx, tz, (pixels, indexSig) -> {
            if (generation != resetGeneration.get()) return;
            if (epochAtRequest != sourceEpoch.get()) return;
            sourcePending.remove(key);
            if (pixels == null) {
                if (TileTrace.enabled()) TileTrace.timed(tx, tz, "src_empty", srcStartNs, "null");
                MapPerf.INSTANCE.sourceEmpty.increment();
                if (!src.hasTileData(tx, tz)) {
                    // The (now complete) index says this tile has no sections at all - the empty
                    // margin around the explored area. That is a verdict, not a transient failure:
                    // blacklisting it directly avoids 4 retried decodes per empty tile.
                    sourceAttempts.remove(key);
                    sourceRetryAt.remove(key);
                    sourceEmpty.add(key);
                    return;
                }
                // Otherwise a null is not proof of an empty tile: the DB may have been reopened, or a
                // section read may have failed and been turned into null by RocksBridge. Retry a few
                // times with backoff before falling back to the negative cache.
                int attempts = sourceAttempts.merge(key, 1, Integer::sum);
                if (attempts >= MAX_SOURCE_ATTEMPTS) {
                    sourceAttempts.remove(key);
                    sourceRetryAt.remove(key);
                    sourceEmpty.add(key);
                } else {
                    sourceRetryAt.put(key, System.currentTimeMillis() + (200L << (attempts - 1)));
                }
                return;
            }
            sourceAttempts.remove(key);
            sourceRetryAt.remove(key);
            if (TileTrace.enabled()) TileTrace.timed(tx, tz, "src_hit", srcStartNs, "pixels=" + pixels.length);
            MapPerf.INSTANCE.sourceHits.increment();
            final boolean hasFallback = pixelsHaveFallback(pixels);
            LiveTile tile = new LiveTile(tx, tz, tileMinWX(tx), tileMinWZ(tz), pixels);
            tile.liveDirty = true;
            tile.sourceFilled = true;
            tile.usedFallbackSlots = hasFallback;
            tile.sourceKeySig = indexSig;
            LiveTile previous = tiles.putIfAbsent(key, tile);
            if (previous == null) {
                liveOnlyTileCount.incrementAndGet();
                markBounds(tx, tz);
                invalidateNeighborColors(tx, tz);
                observeTile(tile);
                contentVersion.incrementAndGet();
                biomeVersion.incrementAndGet();
                scheduleSave(tile);
                if (hasFallback) MapData.INSTANCE.onFallbackDecoded();
            } else {
                previous.sourceFilled = true;
                previous.sourceKeySig = indexSig;
                fillMissing(previous, pixels);
                invalidateNeighborColors(tx, tz);
                scheduleSave(previous);
                if (hasFallback) MapData.INSTANCE.onFallbackDecoded();
            }
        });
    }

    /**
     * Live events create tiles containing only the touched sections. Fill the remaining pixels
     * from the authoritative storage tile so a partially updated tile cannot appear as a small
     * island surrounded by an empty/black rectangle (especially visible at 1:4).
     */
    private void requestSourceFill(int tx, int tz, LiveTile tile) {
        VoxyTileSource src = source;
        if (tile.sourceFilled && !tile.sourceStale) return;
        if (src == null) {
            tile.sourceFilled = true;
            tile.sourceStale = false;
            return;
        }
        // Same gate as requestSourceTile: a fill decodes sections and would bake FALLBACK slots.
        if (!MapData.INSTANCE.isTileDecodeReady()) return;
        long key = key(tx, tz);
        if (sourcePending.contains(key)) return;
        if (sourceEmpty.contains(key)) {
            // The current index proved this tile empty; retrying every visible frame would be pure
            // overhead. The next rescan clears sourceEmpty and a live event marks it stale again.
            tile.sourceStale = false;
            tile.forceSourceReplace = false;
            return;
        }
        if (sourceFillRequestsThisFrame.get() >= 48) return;
        if (sourcePending.size() >= MAX_CONCURRENT_SOURCE_LOADS) return;
        sourceFillRequestsThisFrame.incrementAndGet();
        sourcePending.add(key);
        final long fillStartNs = System.nanoTime();
        if (TileTrace.enabled()) TileTrace.stage(tx, tz, "src_fill_request", "reason=partial");
        final int generation = resetGeneration.get();
        final int epochAtRequest = sourceEpoch.get();
        MapPerf.INSTANCE.sourceRequests.increment();
        src.request(tx, tz, (pixels, indexSig) -> {
            if (generation != resetGeneration.get()) return;
            if (epochAtRequest != sourceEpoch.get()) return;
            sourcePending.remove(key);
            if (pixels == null) {
                if (TileTrace.enabled()) TileTrace.timed(tx, tz, "src_fill_empty", fillStartNs, "null");
                MapPerf.INSTANCE.sourceEmpty.increment();
            } else {
                if (TileTrace.enabled()) TileTrace.timed(tx, tz, "src_fill_hit", fillStartNs, "pixels=" + pixels.length);
                MapPerf.INSTANCE.sourceHits.increment();
            }
            LiveTile current = tiles.get(key);
            if (current == null) {
                if (pixels == null) {
                    sourceEmpty.add(key);
                    return;
                }
                final boolean hasFallback = pixelsHaveFallback(pixels);
                LiveTile created = new LiveTile(tx, tz, tileMinWX(tx), tileMinWZ(tz), pixels);
                created.liveDirty = true;
                created.sourceFilled = true;
                created.usedFallbackSlots = hasFallback;
                created.sourceKeySig = indexSig;
                if (tiles.putIfAbsent(key, created) == null) {
                    liveOnlyTileCount.incrementAndGet();
                    markBounds(tx, tz);
                    invalidateNeighborColors(tx, tz);
                    scheduleSave(created);
                    if (hasFallback) MapData.INSTANCE.onFallbackDecoded();
                }
                return;
            }
            current.sourceFilled = true;
            current.sourceStale = false;
            if (pixels == null) {
                current.forceSourceReplace = false;
                return;
            }
            current.sourceKeySig = indexSig;
            fillMissing(current, pixels);
            scheduleSave(current);
            if (current.usedFallbackSlots) MapData.INSTANCE.onFallbackDecoded();
        });
    }

    private void fillMissing(LiveTile tile, long[] pixels) {
        boolean changed = false;
        // Same lock as the live merge in applySection: both are read-modify-write passes over the
        // tile's pixel array, from different threads.
        synchronized (tile) {
            boolean force = tile.forceSourceReplace;
            for (int i = 0; i < tile.pixels.length; i++) {
                long old = tile.pixels[i];
                long src = pixels[i];
                if (src == VoxyMerge.LONG_EMPTY) continue;
                if (old == VoxyMerge.LONG_EMPTY || detailLevel(src) < detailLevel(old)
                        || (force && detailLevel(src) == detailLevel(old))) {
                    // Replace, not just fill: a live event may have created the pixel from a coarse
                    // LOD, and leaving it would keep a rectangular coarse-height step even though the
                    // storage tile has a much finer sample for the same column. For a dirty tile the
                    // source is authoritative even at the same LOD.
                    tile.pixels[i] = src;
                    changed = true;
                }
            }
            // fillMissing keeps finer existing pixels, so the incoming tile's flag is not enough:
            // recompute from the final array or a lingering FALLBACK slot could get saved to disk.
            tile.usedFallbackSlots = pixelsHaveFallback(tile.pixels);
            tile.forceSourceReplace = false;
        }
        if (changed) {
            tile.liveDirty = true;
            tile.version++;
            tile.fromCache = false;
            tile.colorDirtySinceMs = System.currentTimeMillis();
            if (tile.colorRetryAtMs == 0L) tile.colorRetryAtMs = tile.colorDirtySinceMs + 200L;
            tile.cacheDirty = true;
            tile.textureDirty = true;
            tile.colorPending = false;
            tile.tileMaxLandKnown = false;
            tile.borderHashKnown = false;
            observeTile(tile);
            contentVersion.incrementAndGet();
            biomeVersion.incrementAndGet();
            invalidateNeighborColors(tile.tx, tile.tz);
        }
    }

    private static int detailLevel(long packed) {
        if (packed == VoxyMerge.LONG_EMPTY) return 15;
        int topLvl = (int) ((packed >>> 48) & 0xF);
        int solidLvl = (int) ((packed >>> 16) & 0xF);
        return Math.min(topLvl, solidLvl);
    }

    public void beginFrame() {
        createdThisFrame.set(0);
        colorRequestsThisFrame.set(0);
        seedCreatesThisFrame.set(0);
        seedRefreshesThisFrame.set(0);
        seedRequestsThisFrame.set(0);
        sourceFillRequestsThisFrame.set(0);
        textureFrame++;
        visibleTiles.clear();
        visibleTextures.clear();
        drainSourceBacklog();
    }

    /**
     * Releases off-screen tile textures until the configured VRAM estimate fits. Tile pixels and
     * rgb stay resident, so a later frame re-uploads the texture in well under a millisecond.
     */
    public void endTextureFrame() {
        long budget = Math.max(8L, VoxyMapConfig.GPU_TEXTURE_BUDGET_MB.get()) * 1024L * 1024L;
        long used = 0L;
        int count = 0;
        java.util.List<LiveTile> candidates = new java.util.ArrayList<>();
        for (LiveTile tile : tiles.values()) {
            if (tile.texture == null) continue;
            used += TEXTURE_BYTES;
            count++;
            if (!visibleTextures.contains(tile)) candidates.add(tile);
        }
        if (candidates.isEmpty()) return;
        // Only trim after the hard budget is exceeded; trimming at 75% caused constant
        // off-screen texture release/re-upload when the viewport moved slightly. Hysteresis:
        // release down to 85% once over the budget, then leave the remaining textures alone.
        if (used <= budget) return;
        long low = budget * 85L / 100L;
        candidates.sort(java.util.Comparator.comparingLong(t -> t.lastTextureFrame));
        for (LiveTile tile : candidates) {
            if (used <= low) break;
            tile.releaseGpu();
            used -= TEXTURE_BYTES;
            count--;
            MapPerf.INSTANCE.gpuTextureReleases.increment();
        }
    }

    /** 1.21.1 has no per-draw sampler, so the tile textures themselves switch filter mode. */
    private boolean smoothSampling;

    /**
     * Bilinear sampling while a map pixel is smaller than a device pixel. NEAREST point-samples a
     * single texel out of many at low zoom, which shimmers; LINEAR averages 2x2 instead. Switched
     * back to NEAREST when zoomed in so magnified pixels stay crisp.
     */
    public void setSmoothSampling(boolean smooth) {
        if (smooth == smoothSampling) return;
        smoothSampling = smooth;
        for (LiveTile tile : tiles.values()) {
            if (tile.dynamic != null) tile.dynamic.setFilter(smooth, false);
        }
    }

    public long textureBytes() {
        return (long) textureCount() * TEXTURE_BYTES;
    }

    public LiveTile get(int tx, int tz) {
        return tiles.get(key(tx, tz));
    }

    /** Sets the base snapshot used to lazily seed unmodified tiles. */
    public void setSeed(long[] pixels, int[] rgb, int width, int height, long minWX, long minWZ,
                        int pixelBlocks, int epoch) {
        if (this.seedPixels == pixels && this.seedRgb == rgb && this.seedEpoch == epoch) return;
        this.seedPixels = pixels;
        this.seedRgb = rgb;
        this.seedWidth = width;
        this.seedHeight = height;
        this.seedMinWX = minWX;
        this.seedMinWZ = minWZ;
        this.seedPixelBlocks = Math.max(1, pixelBlocks);
        this.seedEpoch = epoch;
    }

    /**
     * 3D uses the same progressive tile pipeline as 2D: create tiles from the centre outwards and
     * request their colours, using the same per-frame budgets. No GPU texture is needed here.
     */
    public void pumpFor3D(double centerX, double centerZ, int radiusTiles,
                          String style, int sea, int colorEpoch) {
        beginFrame();
        int ccx = tileIndexX(centerX);
        int ccz = tileIndexZ(centerZ);
        int radius = Math.max(1, Math.min(32, radiusTiles));
        setViewportHint(ccx - radius, ccz - radius, ccx + radius, ccz + radius);
        // same colour identity as textureFor(): 3D never bakes textures, so no texture hash here
        int colorHash = tileColorHash(style, sea, colorEpoch);
        for (int r = 0; r <= radius; r++) {
            for (int tx = ccx - r; tx <= ccx + r; tx++) {
                pump3DTile(tx, ccz - r, colorHash);
                if (r != 0) pump3DTile(tx, ccz + r, colorHash);
            }
            for (int tz = ccz - r + 1; tz <= ccz + r - 1; tz++) {
                pump3DTile(ccx - r, tz, colorHash);
                if (r != 0) pump3DTile(ccx + r, tz, colorHash);
            }
        }
        int cap = Math.max(256, VoxyMapConfig.TILE_RESIDENT_CAP.get());
        trimResident(cap, Math.max(256, cap * 7 / 10));
    }

    private void pump3DTile(int tx, int tz, int colorHash) {
        if (!MapData.INSTANCE.isTileDecodeReady()) return;
        LiveTile tile = getOrCreateSeed(tx, tz);
        if (tile == null) return;
        if (tile.usedFallbackSlots && tile.fallbackStrikes < 2) return;
        visibleTiles.add(tile);
        tile.lastAccessFrame = textureFrame;
        if (tile.version != tile.coloredVersion || tile.colorStyleHash != colorHash) {
            if (!tile.colorPending && colorRequestsThisFrame.get() < 12) {
                requestColor(tile, colorHash);
            }
        }
    }

    /**
     * Lazily creates a tile from the base snapshot. Returns null for empty/out-of-seed tiles so the
     * unified renderer does not allocate tiles for the empty margin.
     */
    public LiveTile getOrCreateSeed(int tx, int tz) {
        LiveTile existing = tiles.get(key(tx, tz));
        if (existing != null) {
            existing.lastAccessFrame = textureFrame;
            if (!existing.sourceFilled || existing.sourceStale) requestSourceFill(tx, tz, existing);
            if (existing.seedEpoch < 0 && seedPixels != null && seedRgb != null
                    && seedCreatesThisFrame.get() < 32) {
                seedCreatesThisFrame.incrementAndGet();
                seedExisting(existing);
            }
            return existing;
        }
        if (seedRequestsThisFrame.get() >= 32) return null;
        long key = key(tx, tz);
        // Do not retry the cache/source for a tile that is already being decoded or was proven
        // empty. Without these checks a visible empty margin re-ran loadCached() every frame.
        if (sourcePending.contains(key) || sourceQueued.contains(key) || sourceEmpty.contains(key)) return null;
        if (!seedPending.add(key)) return null;
        seedRequestsThisFrame.incrementAndGet();
        final boolean hasSeed = seedPixels != null && seedRgb != null;
        final int generation = resetGeneration.get();
        if (!hasSeed) {
            VoxyTileSource src0 = source;
            // The source index can prove that a tile has no sections. Avoid an async cache read
            // and a cache-miss counter for that empty margin; cached live-only tiles are still
            // honoured by checking the .vxt file first.
            if (src0 != null && !src0.hasTileData(tx, tz) && !hasCacheFile(tx, tz)) {
                seedPending.remove(key);
                sourceEmpty.add(key);
                if (TileTrace.enabled()) TileTrace.stage(tx, tz, "cache_skip_empty", "source-index-empty");
                return null;
            }
            final int cacheAtRequest = cacheEpoch.get();
            final long cacheStartNs = System.nanoTime();
            if (TileTrace.enabled()) TileTrace.stage(tx, tz, "cache_submit", "file=" + cacheFile(tx, tz).getFileName());
            SEED_IO.submit(() -> {
                if (cacheAtRequest != cacheEpoch.get()) return;
                final long ioStartNs = System.nanoTime();
                if (TileTrace.enabled()) TileTrace.timed(tx, tz, "cache_queue", cacheStartNs, "seed-worker");
                LiveTile cached = loadCached(tx, tz);
                if (TileTrace.enabled()) {
                    TileTrace.timed(tx, tz, "cache_io", ioStartNs,
                            cached == null ? "miss" : "hit");
                }
                Minecraft.getInstance().execute(() -> {
                    if (cacheAtRequest != cacheEpoch.get()) return;
                    if (generation != resetGeneration.get()) return;
                    seedPending.remove(key);
                    if (cached == null) {
                        if (TileTrace.enabled()) {
                            TileTrace.timed(tx, tz, "cache_miss", cacheStartNs, "file-missing-or-invalid");
                        }
                        MapPerf.INSTANCE.cacheMisses.increment();
                        requestSourceTile(tx, tz, key);
                        return;
                    }
                    if (TileTrace.enabled()) TileTrace.timed(tx, tz, "cache_hit", cacheStartNs, "fromCache");
                    MapPerf.INSTANCE.cacheHits.increment();
                    LiveTile previous = tiles.putIfAbsent(key, cached);
                    if (previous == null) {
                        liveOnlyTileCount.incrementAndGet();
                        markBounds(tx, tz);
                        invalidateNeighborColors(tx, tz);
                        observeTile(cached);
                        contentVersion.incrementAndGet();
                        biomeVersion.incrementAndGet();
                    }
                });
            });
            return null;
        }
        final long[] srcPixels = seedPixels;
        final int[] srcRgb = seedRgb;
        final int srcWidth = seedWidth, srcHeight = seedHeight;
        final long srcMinWX = seedMinWX, srcMinWZ = seedMinWZ;
        final int srcPb = seedPixelBlocks;
        final int srcEpoch = seedEpoch;
        SEED_IO.submit(() -> {
            LiveTile built = buildSeedTile(tx, tz, srcPixels, srcRgb, srcWidth, srcHeight,
                    srcMinWX, srcMinWZ, srcPb, srcEpoch);
            if (built == null) built = loadCached(tx, tz);
            final LiveTile result = built;
            Minecraft.getInstance().execute(() -> {
                if (generation != resetGeneration.get()) return;
                seedPending.remove(key);
                if (result == null) {
                    requestSourceTile(tx, tz, key);
                    return;
                }
                LiveTile previous = tiles.putIfAbsent(key, result);
                if (previous == null) {
                    seedTileCount.incrementAndGet();
                    markBounds(tx, tz);
                    invalidateNeighborColors(tx, tz);
                    observeTile(result);
                    contentVersion.incrementAndGet();
                    biomeVersion.incrementAndGet();
                }
            });
        });
        return null; // the renderer retries next frame; preview hides the gap
    }

    private LiveTile buildSeedTile(int tx, int tz, long[] srcPixels, int[] srcRgb,
                                   int srcWidth, int srcHeight, long srcMinWX, long srcMinWZ,
                                   int srcPb, int srcEpoch) {
        if (srcPixels == null || srcRgb == null || srcWidth <= 0 || srcHeight <= 0) return null;
        long tileWorldX = tileMinWX(tx);
        long tileWorldZ = tileMinWZ(tz);
        int px0 = (int) Math.floorDiv(tileWorldX - srcMinWX, Math.max(1, srcPb));
        int pz0 = (int) Math.floorDiv(tileWorldZ - srcMinWZ, Math.max(1, srcPb));
        LiveTile tile = new LiveTile(tx, tz, tileWorldX, tileWorldZ);
        boolean any = false;
        for (int z = 0; z < TILE_PIXELS; z++) {
            int sz = pz0 + z;
            if (sz < 0 || sz >= srcHeight) continue;
            for (int x = 0; x < TILE_PIXELS; x++) {
                int sx = px0 + x;
                if (sx < 0 || sx >= srcWidth) continue;
                int si = sz * srcWidth + sx;
                if (si >= srcPixels.length || si >= srcRgb.length) continue;
                tile.pixels[z * TILE_PIXELS + x] = srcPixels[si];
                int c = srcRgb[si];
                if (tile.rgb == null) tile.rgb = new int[TILE_PIXELS * TILE_PIXELS];
                tile.rgb[z * TILE_PIXELS + x] = c;
                if ((c >>> 24) != 0) any = true;
            }
        }
        if (!any) return null;
        tile.seedEpoch = srcEpoch;
        return tile;
    }

    private Path cacheFile(int tx, int tz) {
        return cacheDir.resolve(tx + "_" + tz + ".vxt");
    }

    private boolean hasCacheFile(int tx, int tz) {
        return cacheDir != null && Files.isRegularFile(cacheFile(tx, tz));
    }

    private LiveTile loadCached(int tx, int tz) {
        if (cacheDir == null) return null;
        try {
            return loadCachedFile(tx, tz);
        } catch (Throwable t) {
            // A corrupt/partially written .vxt must never escape: the SEED_IO callback would be
            // skipped and getOrCreateSeed would re-submit the same tile every frame.
            if (TileTrace.enabled()) {
                TileTrace.stage(tx, tz, "cache_read_error",
                        t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            return null;
        }
    }

    /** Scratch decompression target for the cache loader; a tile payload is 512 KiB per thread. */
    private static final ThreadLocal<byte[]> TILE_RAW_SCRATCH = new ThreadLocal<>();

    private static byte[] decompressTile(byte[] comp) {
        byte[] dst = TILE_RAW_SCRATCH.get();
        if (dst == null) {
            dst = new byte[TILE_PIXELS * TILE_PIXELS * Long.BYTES];
            TILE_RAW_SCRATCH.set(dst);
        }
        long n = Zstd.decompress(dst, comp);
        return n == TILE_PIXELS * TILE_PIXELS * Long.BYTES ? dst : null;
    }

    private LiveTile loadCachedFile(int tx, int tz) throws Exception {
        Path file = cacheFile(tx, tz);
        if (!Files.isRegularFile(file)) {
            if (TileTrace.enabled()) TileTrace.stage(tx, tz, "cache_no_file", file.getFileName().toString());
            return null;
        }
        // One read of the whole file and a buffer-based header parse: the twelve small reads of the
        // DataInputStream version cost more than the 512 KiB payload decode.
        byte[] all = Files.readAllBytes(file);
        ByteBuffer in = ByteBuffer.wrap(all).order(ByteOrder.BIG_ENDIAN);
        if (all.length < 44) {
            if (TileTrace.enabled()) TileTrace.stage(tx, tz, "cache_truncated", "bytes=" + all.length);
            return null;
        }
        int magic = in.getInt();
        int version = in.getInt();
        if (magic != CACHE_MAGIC || version != CACHE_VERSION) {
            if (TileTrace.enabled()) TileTrace.stage(tx, tz, "cache_bad_header",
                    "magic=" + Integer.toHexString(magic) + " version=" + version);
            return null;
        }
        int ftx = in.getInt(), ftz = in.getInt();
        long fminX = in.getLong(), fminZ = in.getLong();
        int fpb = in.getInt();
        int fMaxLod = in.getInt();
        int fPalette = in.getInt();
        int rawLen = in.getInt();
        int fmaxLand = in.getInt();
        if (ftx != tx || ftz != tz || fpb != pixelBlocks
                || fMaxLod != maxLodLevel()
                || fPalette != SurfaceClassTable.INSTANCE.version()
                || fminX != tileMinWX(tx) || fminZ != tileMinWZ(tz)
                || rawLen != TILE_PIXELS * TILE_PIXELS * Long.BYTES) {
            if (TileTrace.enabled()) TileTrace.stage(tx, tz, "cache_geom_mismatch",
                    "tx=" + ftx + " tz=" + ftz + " pb=" + fpb + " lod=" + fMaxLod + " raw=" + rawLen);
            return null;
        }
        byte[] comp = java.util.Arrays.copyOfRange(all, in.position(), all.length);
        byte[] raw = decompressTile(comp);
        if (raw == null) {
            if (TileTrace.enabled()) TileTrace.stage(tx, tz, "cache_bad_payload",
                    "comp=" + comp.length);
            return null;
        }
        LiveTile tile = new LiveTile(tx, tz, tileMinWX(tx), tileMinWZ(tz));
        // Bulk copy of the 65536 little-endian longs instead of a per-element getLong loop.
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
                .get(tile.pixels, 0, tile.pixels.length);
        tile.tileMaxLand = fmaxLand;
        tile.tileMaxLandKnown = true;
        tile.liveDirty = true; // cached pixels have no colour; let the live pipeline colour them
        // The cache already contains a complete pixel field. Marking sourceFilled avoids a
        // pointless RocksDB refill every time a cached tile moves back into view.
        tile.sourceFilled = true;
        tile.fromCache = true;
        tile.cacheDirty = false;
        tile.cacheSavedVersion = tile.version;
        // remember which section-key set the cached pixels correspond to, so a later soft-stale
        // pass only re-queries tiles whose source keys actually changed. Note: the cache file
        // may predate the current index, so adopting today's signature is optimistic; the
        // closed-map dirty-tile list covers the sections written since the last save.
        VoxyTileSource src = source;
        tile.sourceKeySig = src == null ? 0L : src.tileKeySignature(tx, tz);
        // saveCached() refuses to write a tile that still contains FALLBACK (unknown material class)
        // slots, so a current-version file can never contain one: no need to scan 65536 pixels.
        tile.usedFallbackSlots = false;
        return tile;
    }

    /** LOD cap of the on-disk section index: part of what the cached pixels mean. */
    private static int maxLodLevel() {
        return MapData.INSTANCE.maxLodLevel();
    }

    private void saveCached(LiveTile tile) {
        if (cacheDir == null || !cacheReady || tile.seedEpoch >= 0 || !tile.sourceFilled
                || tile.usedFallbackSlots) return;
        final long saveStartNs = System.nanoTime();
        final int savingVersion = tile.version;
        try {
            Files.createDirectories(cacheDir);
            ByteBuffer raw = ByteBuffer.allocate(TILE_PIXELS * TILE_PIXELS * Long.BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN);
            raw.asLongBuffer().put(tile.pixels);
            // NOTE: use the allocating API. In the bundled zstd-jni 1.5.6-3 the "write into the
            // caller's array" variants (compressByteArray/decompressByteArray) return a size but
            // leave the destination zero-filled, which produced corrupt .vxt files.
            byte[] comp = Zstd.compress(raw.array(), 3);
            Path file = cacheFile(tile.tx, tile.tz);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(
                    new java.io.BufferedOutputStream(Files.newOutputStream(tmp), 64 * 1024))) {
                out.writeInt(CACHE_MAGIC);
                out.writeInt(CACHE_VERSION);
                out.writeInt(tile.tx);
                out.writeInt(tile.tz);
                out.writeLong(tile.minWX);
                out.writeLong(tile.minWZ);
                out.writeInt(pixelBlocks);
                // Inputs that change what a cached pixel means: the LOD cap decides which section
                // levels cover the tile, the palette version decides what the packed slot means.
                out.writeInt(maxLodLevel());
                out.writeInt(SurfaceClassTable.INSTANCE.version());
                out.writeInt(raw.capacity());
                out.writeInt(tile.tileMaxLand);
                out.write(comp);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            if (tile.version == savingVersion) {
                tile.cacheDirty = false;
                tile.cacheSavedVersion = savingVersion;
            }
            if ((cacheSaves.incrementAndGet() & 511) == 0) CACHE_IO.submit(this::cleanupCache);
            if (TileTrace.enabled()) TileTrace.timed(tile.tx, tile.tz, "cache_save_done", saveStartNs, "bytes=" + comp.length);
        } catch (Throwable ignored) {
            if (TileTrace.enabled()) TileTrace.timed(tile.tx, tile.tz, "cache_save_error", saveStartNs, "exception");
        }
    }
    private void refreshSeed(LiveTile tile) {
        long[] srcPixels = seedPixels;
        int[] srcRgb = seedRgb;
        if (srcPixels == null || srcRgb == null) return;
        int px0 = (int) Math.floorDiv(tile.minWX - seedMinWX, seedPixelBlocks);
        int pz0 = (int) Math.floorDiv(tile.minWZ - seedMinWZ, seedPixelBlocks);
        if (tile.rgb == null) tile.rgb = new int[TILE_PIXELS * TILE_PIXELS];
        for (int z = 0; z < TILE_PIXELS; z++) {
            int sz = pz0 + z;
            if (sz < 0 || sz >= seedHeight) continue;
            for (int x = 0; x < TILE_PIXELS; x++) {
                int sx = px0 + x;
                if (sx < 0 || sx >= seedWidth) continue;
                int si = sz * seedWidth + sx;
                if (si >= srcPixels.length || si >= srcRgb.length) continue;
                tile.pixels[z * TILE_PIXELS + x] = srcPixels[si];
                int c = srcRgb[si];
                if (tile.rgb == null) tile.rgb = new int[TILE_PIXELS * TILE_PIXELS];
                tile.rgb[z * TILE_PIXELS + x] = c;
            }
        }
        tile.seedEpoch = seedEpoch;
        tile.textureDirty = true;
    }

    /**
     * A tile may be created by the event worker before the first frame has seeded it (very common
     * after a map-scale change). Fill it from the base snapshot so it cannot stay as a coarse,
     * live-only patch surrounded by fine seeded tiles.
     */
    private void seedExisting(LiveTile tile) {
        long[] srcPixels = seedPixels;
        int[] srcRgb = seedRgb;
        if (srcPixels == null || srcRgb == null) return;
        int px0 = (int) Math.floorDiv(tile.minWX - seedMinWX, seedPixelBlocks);
        int pz0 = (int) Math.floorDiv(tile.minWZ - seedMinWZ, seedPixelBlocks);
        if (tile.rgb == null) tile.rgb = new int[TILE_PIXELS * TILE_PIXELS];
        for (int z = 0; z < TILE_PIXELS; z++) {
            int sz = pz0 + z;
            if (sz < 0 || sz >= seedHeight) continue;
            for (int x = 0; x < TILE_PIXELS; x++) {
                int sx = px0 + x;
                if (sx < 0 || sx >= seedWidth) continue;
                int si = sz * seedWidth + sx;
                if (si >= srcPixels.length || si >= srcRgb.length) continue;
                int di = z * TILE_PIXELS + x;
                if (tile.pixels[di] == VoxyMerge.LONG_EMPTY) tile.pixels[di] = srcPixels[si];
                tile.rgb[di] = srcRgb[si];
            }
        }
        tile.seedEpoch = seedEpoch;
        tile.textureDirty = true;
    }

    public int tileIndexX(double worldX) {
        return (int) Math.floorDiv((long) Math.floor(worldX) - minWX,
                (long) TILE_PIXELS * pixelBlocks);
    }

    public int tileIndexZ(double worldZ) {
        return (int) Math.floorDiv((long) Math.floor(worldZ) - minWZ,
                (long) TILE_PIXELS * pixelBlocks);
    }

    public long tileMinWX(int tx) {
        return minWX + (long) tx * TILE_PIXELS * pixelBlocks;
    }

    public long tileMinWZ(int tz) {
        return minWZ + (long) tz * TILE_PIXELS * pixelBlocks;
    }

    private static long key(int tx, int tz) {
        return ((long) tx << 32) | (tz & 0xFFFFFFFFL);
    }

    /** Applies one live Voxy section; called from the Voxy event worker, one thread at a time. */
    public void applySection(long key, long[] raw, Set<Long> waterIds) {
        MapData.DimensionRules rules = MapData.dimensionRules();
        if (rules.skipCeiling) {
            // Nether: a column's height depends on the whole stack above the section (roof + the
            // first real opening), so one live section cannot be merged into a pixel without
            // introducing a second, inconsistent rule next to the tile builder's. Feed the index
            // and ask for a source re-fill of the covered tiles instead; they recompute with the
            // roof rule on their next visible pass.
            VoxyTileSource src = source;
            if (src != null) src.addLiveKey(key);
            lastLiveApplyMs = System.currentTimeMillis();
            markSectionTilesForRefresh(key);
            return;
        }
        long[] cols = VoxySectionDecoder.decode(key, raw, waterIds,
                rules.buriedRule, rules.skipCeiling);
        if (cols == null) return;
        sectionCount.incrementAndGet();
        int lvl = (int) ((key >>> 60) & 0xF);
        int scale = 1 << lvl;
        int sx = (int) ((key << 36) >> 40);
        int sz = (int) ((key << 12) >> 40);
        int sy = (int) ((key << 4) >> 56);
        int sectionMinY = sy * 32 * scale;
        // Feed the section index incrementally: the live callback is exactly the set of keys Voxy
        // wrote, so the map no longer needs a full RocksDB key scan every few seconds to learn them.
        VoxyTileSource src = source;
        if (src != null) src.addLiveKey(key);
        // The ramp (highest land) is learned from the decoded columns directly, so limiting live
        // tile creation to the viewport does not make the colour ramp drift while panning.
        observeLiveColumns(cols);
        lastLiveApplyMs = System.currentTimeMillis();
        boolean sectionFallback = false;
        java.util.Set<LiveTile> touched = new java.util.HashSet<>();
        for (int c = 0; c < 1024; c++) {
            long packed = cols[c];
            if (packed == VoxyMerge.LONG_EMPTY) continue;
            // an all-air section column only affects existing pixels (it can lock a buried fine
            // surface); it must never create a tile of its own
            boolean empty = packed == VoxyMerge.EMPTY_COLUMN;
            long wx0 = (long) (sx * 32 + (c & 31)) * scale;
            long wz0 = (long) (sz * 32 + (c >> 5)) * scale;
            int px0 = (int) Math.floorDiv(wx0 - minWX, pixelBlocks);
            int px1 = (int) Math.floorDiv(wx0 + scale - 1 - minWX, pixelBlocks);
            int pz0 = (int) Math.floorDiv(wz0 - minWZ, pixelBlocks);
            int pz1 = (int) Math.floorDiv(wz0 + scale - 1 - minWZ, pixelBlocks);
            for (int pz = pz0; pz <= pz1; pz++) {
                int tz = Math.floorDiv(pz, TILE_PIXELS);
                int localZ = pz - tz * TILE_PIXELS;
                for (int px = px0; px <= px1; px++) {
                    int tx = Math.floorDiv(px, TILE_PIXELS);
                    int localX = px - tx * TILE_PIXELS;
                    LiveTile tile = tiles.get(key(tx, tz));
                    if (tile == null) {
                        if (empty) continue;
                        if (!liveTileInViewport(tx, tz)) {
                            // Off-screen: do not materialise a 512 KiB tile for it. The section key
                            // is in the index (added above) and the negative cache is dropped, so a
                            // later scroll into view loads it through the normal source path.
                            sourceEmpty.remove(key(tx, tz));
                            continue;
                        }
                        LiveTile created = new LiveTile(tx, tz, tileMinWX(tx), tileMinWZ(tz));
                        tile = tiles.putIfAbsent(key(tx, tz), created);
                        if (tile == null) {
                            tile = created;
                            liveOnlyTileCount.incrementAndGet();
                            markBounds(tx, tz);
                        }
                    }
                    int idx = localZ * TILE_PIXELS + localX;
                    // The client thread can be merging the same tile in fillMissing() right now; a
                    // bare read-modify-write would lose one of the two updates (and the version
                    // bump that makes the texture repaint).
                    boolean mergedHere = false;
                    synchronized (tile) {
                        long prev = tile.pixels[idx];
                        long merged;
                        if (empty) {
                            merged = VoxyMerge.mergeEmptyColumn(prev, lvl, sectionMinY);
                        } else {
                            merged = VoxyMerge.mergeColumn(prev, lvl,
                                    (int) ((packed >>> 24) & 0xFFFF) - 32768,
                                    (int) (packed & 0xFFFF) - 32768,
                                    (packed & (1L << 52)) != 0,
                                    (int) ((packed >>> 53) & 0x1FF),
                                    (int) ((packed >>> 40) & 0xFF));
                        }
                        if (merged != prev) {
                            // Voxy re-sends sections while it refines LOD data; only a real pixel
                            // change may invalidate the tile colour/texture (otherwise every
                            // duplicate event repainted the same tile for nothing).
                            tile.pixels[idx] = merged;
                            mergedHere = true;
                        }
                    }
                    if (mergedHere) {
                        touched.add(tile);
                        if (!empty && ((packed >>> 40) & SurfaceClassTable.SLOT_MASK) == 0) {
                            sectionFallback = true;
                        }
                    }
                }
            }
        }
        long nowLive = System.currentTimeMillis();
        for (LiveTile t : touched) {
            if (sectionFallback) t.usedFallbackSlots = true;
            t.liveDirty = true;
            t.version++;
            t.fromCache = false;
            t.cacheDirty = true;
            t.colorEpoch++;
            t.colorDirtySinceMs = nowLive;
            if (t.colorRetryAtMs == 0L && t.coloredVersion >= 0) {
                // Throttle REPAINTS only: a tile that has never been coloured must show up
                // immediately (first paint of a live tile is not a "re"paint).
                t.colorRetryAtMs = nowLive + liveRepaintDelayMs();
            }
            t.textureDirty = true;
            t.tileMaxLandKnown = false;
            t.borderHashKnown = false;
            observeTile(t);
            contentVersion.incrementAndGet();
            biomeVersion.incrementAndGet();
            invalidateNeighborColors(t.tx, t.tz);
        }
        if (sectionFallback) MapData.INSTANCE.onFallbackDecoded();
    }

    /**
     * Learns the highest dry land from a decoded live section without materialising a tile. Coarse
     * columns are allowed to raise the ramp; the value is monotonic per session like the tile path.
     */
    private void observeLiveColumns(long[] cols) {
        int max = Integer.MIN_VALUE;
        for (long packed : cols) {
            if (packed == VoxyMerge.LONG_EMPTY || packed == VoxyMerge.EMPTY_COLUMN) continue;
            int top = landTopOfPacked(packed);
            if (top > max) max = top;
        }
        if (max == Integer.MIN_VALUE || max <= maxLandY.get()) return;
        maxLandY.set(max);
        if (max > persistedMaxLand) {
            persistedMaxLand = max;
            persistMaxLand();
        }
        rampVersion.incrementAndGet();
        lastRampChangeMs = System.currentTimeMillis();
    }

    /**
     * Makes sure a texture exists for this live tile. Full-style colouring is queued on the
     * map loader (serialized with global refreshes) and the GPU upload is rate-limited.
     */
    public ResourceLocation textureFor(LiveTile tile, String style, int sea, int colorEpoch) {
        if (tile == null) return null;
        if (tile.seenMs == 0L) tile.seenMs = System.currentTimeMillis();
        // Pin the tile as visible BEFORE any early return below. The draw loop only calls this for
        // tiles inside the viewport, so an on-screen tile must never be evicted - even while it
        // cannot be coloured yet (mapping scan in flight, or a decode that hit unknown block
        // states). It used to be pinned only on the fully-drawn path, so trimResident evicted
        // exactly those tiles: the next frame re-created and re-decoded them, that decode
        // re-triggered a mapping reload, the reload un-pinned the whole viewport (isTileDecodeReady
        // is false during the scan) and the entire viewport was evicted again - the "tiles keep
        // reloading at low zoom" loop.
        visibleTiles.add(tile);
        tile.lastAccessFrame = textureFrame;
        // Do not colour anything before the surface-class/biome tables are published: slot 0 would
        // paint the whole tile FALLBACK grey, and the plains biome-tint fallback would be wrong.
        // Keep returning the already-built texture so a reload does not flicker the map.
        if (!MapData.INSTANCE.isTileDecodeReady()) return tile.texture;
        if (tile.usedFallbackSlots && tile.fallbackStrikes < 2) {
            // Pixels decoded with an unknown surface class are queued for a re-decode after the
            // mapping table reloads; keep the old texture instead of flashing a grey tile.
            return tile.texture;
        }
        visibleTextures.add(tile);
        tile.lastTextureFrame = textureFrame;
        // M1: two identities. The colour hash is shared with pumpFor3D, the texture hash adds the
        // render-only biome-border flag. Mixing them made every 2D<->3D switch look stale and
        // forced a full CPU recolour; and toggling the biome overlay recoloured instead of only
        // re-baking the texture.
        int colorHash = tileColorHash(style, sea, colorEpoch);
        int textureHash = tileTextureHash(style, sea, colorEpoch);
        if (tile.seedEpoch >= 0) {
            // Tiles covered by the base snapshot keep the proven base colour pipeline. Live
            // colouring is currently only used for genuinely new tiles outside the snapshot.
            if (tile.seedEpoch != seedEpoch && seedRefreshesThisFrame.get() < 10) {
                seedRefreshesThisFrame.incrementAndGet();
                refreshSeed(tile);
            }
            if (tile.rgb == null) return tile.texture;
            if (tile.texture == null || tile.textureDirty || tile.textureEpoch != textureHash) {
                if (createdThisFrame.get() >= 12) return tile.texture;
                buildTexture(tile, textureHash);
            }
            return tile.texture;
        }
        if (!tile.liveDirty) {
            if (tile.seedEpoch != seedEpoch) refreshSeed(tile);
            if (tile.rgb == null) return tile.texture;
            if (tile.texture == null || tile.textureDirty || tile.textureEpoch != textureHash) {
                if (createdThisFrame.get() >= 12) return tile.texture;
                buildTexture(tile, textureHash);
            }
            return tile.texture;
        }
        if (tile.texture != null && tile.textureEpoch == textureHash && !tile.textureDirty) {
            return tile.texture;
        }
        // Live-created tiles can be partial until their source fill arrives. Colouring them now
        // guarantees the fill will bump their version and cancel the in-flight colour job.
        if (!liveTileDrawable(tile)) return tile.texture;
        if (tile.version != tile.coloredVersion || tile.colorStyleHash != colorHash) {
            long now = System.currentTimeMillis();
            // One deadline per invalidation burst: continuous neighbour/live updates coalesce into
            // one recolour per ~500ms instead of cancelling and rebuilding every second.
            if (!tile.colorPending
                    && (tile.colorRetryAtMs == 0L || now >= tile.colorRetryAtMs)
                    && colorRequestsThisFrame.get() < 12) {
                requestColor(tile, colorHash);
            }
            return tile.texture;
        }
        if (tile.rgb == null) return tile.texture;
        if (createdThisFrame.get() >= 12) return tile.texture;
        buildTexture(tile, textureHash);
        return tile.texture;
    }

    /**
     * Colour cache identity. Must stay identical to the hash {@link #pumpFor3D} uses: any
     * render-only flag added here would invalidate the other path's colour jobs.
     */
    private int tileColorHash(String style, int sea, int colorEpoch) {
        // the palette JSON version is part of the identity: editing surface_classes.json must
        // re-bake colours (and textures) without forcing a pixel-cache rebuild. The colour-settings
        // epoch makes every explicit invalidation (contour overlay, light strength, biome colours,
        // ramp change) a new identity, so the 3D stamp changes and the tile is rebuilt + re-uploaded.
        return ((((style == null ? 0 : style.hashCode()) * 31 + sea) * 31 + colorEpoch) * 31
                + SurfaceClassTable.INSTANCE.version()) * 31 + colorSettingsEpoch.get();
    }

    /** Texture identity: the colour hash plus render-only flags (baked biome borders). */
    private int tileTextureHash(String style, int sea, int colorEpoch) {
        return tileColorHash(style, sea, colorEpoch) * 31 + (MapData.INSTANCE.isBiomeOverlay() ? 1 : 0);
    }

    private void requestColor(LiveTile tile, int colorHash) {
        // Backpressure: keep at most ~4 jobs per colour thread queued. Without this a zoomed-out
        // viewport queues hundreds of jobs; each waits long enough that live updates make it stale,
        // which is pure wasted work (and the biggest cost at low zoom).
        int budget = Math.max(8, Runtime.getRuntime().availableProcessors());
        if (MapData.INSTANCE.tileColorJobsInFlight() >= budget) return;
        // Remember whether this pass has to clamp the 8px neighbour halo. A clamped halo makes the
        // hillshade/contour of the border pixels wrong (the visible seam), so the tile has to be
        // re-coloured as soon as the missing neighbour lands - not after the repaint throttle.
        boolean haloMissing = false;
        for (int dz = -1; dz <= 1 && !haloMissing; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                if (tiles.get(key(tile.tx + dx, tile.tz + dz)) == null) {
                    haloMissing = true;
                    break;
                }
            }
        }
        tile.haloMissing = haloMissing;
        tile.colorPending = true;
        tile.colorRetryAtMs = 0L;
        colorRequestsThisFrame.incrementAndGet();
        MapPerf.INSTANCE.colorRequests.increment();
        final long colorStartNs = System.nanoTime();
        if (TileTrace.enabled()) TileTrace.stage(tile.tx, tile.tz, "color_request", "version=" + tile.version);
        final int version = tile.version;
        final int epoch = tile.colorEpoch;
        final int halo = 8;
        final int hw = TILE_PIXELS + halo * 2;
        long minX = tile.minWX - (long) halo * pixelBlocks;
        long minZ = tile.minWZ - (long) halo * pixelBlocks;
        MapData.INSTANCE.submitTileColor(hw, hw, minX, minZ, pixelBlocks, full -> {
            tile.colorPending = false;
            if (full == null || full.length < hw * hw) {
                // No halo yet (neighbour not ready / map closing). Back off before retrying.
                tile.colorDirtySinceMs = System.currentTimeMillis();
                tile.colorRetryAtMs = tile.colorDirtySinceMs + liveRepaintDelayMs();
                if (TileTrace.enabled()) TileTrace.timed(tile.tx, tile.tz, "color_empty", colorStartNs, "null");
                return;
            }
            // A newer colour result is already on screen: this one is older data, drop it.
            if (tile.coloredVersion > version) {
                if (TileTrace.enabled()) TileTrace.timed(tile.tx, tile.tz, "color_stale", colorStartNs, "superseded");
                MapPerf.INSTANCE.colorStale.increment();
                return;
            }
            if (tile.coloredVersion == version && tile.colorStyleHash == colorHash) {
                return; // identical result already applied
            }
            boolean stale = tile.version != version || tile.colorEpoch != epoch;
            int[] cropped = new int[TILE_PIXELS * TILE_PIXELS];
            for (int z = 0; z < TILE_PIXELS; z++) {
                System.arraycopy(full, (z + halo) * hw + halo, cropped, z * TILE_PIXELS, TILE_PIXELS);
            }
            tile.rgb = cropped;
            tile.coloredVersion = version;
            tile.colorStyleHash = colorHash;
            tile.textureDirty = true;
            colorVersion.incrementAndGet();
            if (stale) {
                // Live pixels changed while this job ran. The result is still newer than what is on
                // screen, so apply it instead of throwing it away and re-running immediately; the
                // normal repaint interval schedules the next (correct) pass.
                MapPerf.INSTANCE.colorStaleApplied.increment();
                // Same rule as in invalidateNeighborColors: a tile whose halo was clamped must not
                // wait for the repaint throttle on top of being re-coloured.
                tile.colorRetryAtMs = tile.haloMissing
                        ? 0L : System.currentTimeMillis() + liveRepaintDelayMs();
                if (TileTrace.enabled()) TileTrace.timed(tile.tx, tile.tz, "color_done_stale", colorStartNs,
                        "version=" + version + " now=" + tile.version);
            } else {
                MapPerf.INSTANCE.colorDone.increment();
                if (TileTrace.enabled()) TileTrace.timed(tile.tx, tile.tz, "color_done", colorStartNs, "version=" + version);
            }
        }, () -> buildColorHalo(tile, halo), () -> true);
    }

    /**
     * Wait for already-created neighbours to finish their source fill before colouring: a fill
     * bumps the neighbour version and would immediately cancel this tile's colour job.
     *
     * <p>A live tile that has been waiting longer than {@link #LIVE_PARTIAL_DRAW_GRACE_MS} is
     * drawn anyway: its own live pixels are real, {@link #buildColorHalo} clamps missing neighbours
     * to the tile edge, and the later source fill bumps the version and recolours it. Without this
     * fallback a fresh world whose sections are newer than the source index stayed permanently
     * black instead of showing the data it already had.</p>
     */
    private boolean liveTileDrawable(LiveTile tile) {
        // The halo does NOT have to be complete before colouring any more. Forcing all 8 neighbours
        // to be source-filled first made a cold zoomed-out open wait several seconds before the
        // first coloured tile; buildColorHalo clamps missing edges, and each neighbour that arrives
        // later calls invalidateNeighborColors() so the tile is recoloured exactly once.
        // Neighbours are deliberately NOT prefetched here: they consume the per-frame request
        // budget and starved the actual viewport tiles (measured: resident tile count grew far
        // slower during a cold zoomed-out load).
        if (tile.sourceFilled) return true;
        return System.currentTimeMillis() - tile.createdMs >= LIVE_PARTIAL_DRAW_GRACE_MS;
    }

    /**
     * Builds the 8px neighbour halo on the loader thread. The neighbour references are looked up
     * once per 3×3 block; the previous version did a ConcurrentHashMap lookup per halo pixel
     * (272×272 ≈ 74k lookups per tile, tens of millions while a zoomed-out map loads).
     */
    private long[] buildColorHalo(LiveTile tile, int halo) {
        int hw = TILE_PIXELS + halo * 2;
        long[] withHalo = new long[hw * hw];
        LiveTile[] n = new LiveTile[9];
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                n[(dz + 1) * 3 + (dx + 1)] = tiles.get(key(tile.tx + dx, tile.tz + dz));
            }
        }
        final long[] own = tile.pixels;
        for (int z = 0; z < hw; z++) {
            int oz = z - halo;
            int dz = oz < 0 ? -1 : (oz >= TILE_PIXELS ? 1 : 0);
            int lz = oz - dz * TILE_PIXELS;
            for (int x = 0; x < hw; x++) {
                int ox = x - halo;
                int dx = ox < 0 ? -1 : (ox >= TILE_PIXELS ? 1 : 0);
                int lx = ox - dx * TILE_PIXELS;
                LiveTile src = n[(dz + 1) * 3 + (dx + 1)];
                withHalo[z * hw + x] = src != null
                        ? src.pixels[lz * TILE_PIXELS + lx]
                        : own[Math.max(0, Math.min(TILE_PIXELS - 1, ox))
                            * TILE_PIXELS + Math.max(0, Math.min(TILE_PIXELS - 1, lx))];
            }
        }
        return withHalo;
    }

    /** Marks the given tiles for a texture rebuild (hovered-biome highlight moved). */
    public void invalidateHoverTextures(java.util.Collection<Long> tileKeys) {
        if (tileKeys == null || tileKeys.isEmpty()) return;
        for (Long k : tileKeys) {
            LiveTile t = tiles.get(k);
            if (t != null) t.textureDirty = true;
        }
    }

    /** @param textureHash identity of the baked texture (colour hash + render-only flags) */
    private void buildTexture(LiveTile tile, int textureHash) {
        createdThisFrame.incrementAndGet();
        MapPerf.INSTANCE.textureBuilds.increment();
        final long textureStartNs = System.nanoTime();
        if (TileTrace.enabled()) TileTrace.stage(tile.tx, tile.tz, "texture_build", "tex=" + textureHash);
        NativeImage image = new NativeImage(TILE_PIXELS, TILE_PIXELS, false);
        int[] rgb = tile.rgb;
        boolean biomes = MapData.INSTANCE.isBiomeOverlay();
        // Hovered biome tint: baked into this texture, next to the border stipple, so 2D needs no
        // separate overlay quad (that is what used to drift out of alignment).
        final boolean hoverOn = biomes && MapData.INSTANCE.hoverActive();
        final int hoverBiome = hoverOn ? MapData.INSTANCE.hoverBiomeId() : -1;
        long[] eastPixels = null;
        long[] southPixels = null;
        if (biomes) {
            LiveTile east = get(tile.tx + 1, tile.tz);
            LiveTile south = get(tile.tx, tile.tz + 1);
            eastPixels = east == null ? null : east.pixels;
            southPixels = south == null ? null : south.pixels;
        }
        for (int i = 0; i < TILE_PIXELS * TILE_PIXELS; i++) {
            int c = rgb[i];
            if (biomes) {
                int x = i % TILE_PIXELS;
                int y = i / TILE_PIXELS;
                long packed = tile.pixels[i];
                if (packed != VoxyMerge.LONG_EMPTY) {
                    int biome = (int) ((packed >>> 53) & 0x1FF);
                    long east = x < TILE_PIXELS - 1 ? tile.pixels[i + 1]
                            : (eastPixels == null ? VoxyMerge.LONG_EMPTY : eastPixels[y * TILE_PIXELS]);
                    long south = y < TILE_PIXELS - 1 ? tile.pixels[i + TILE_PIXELS]
                            : (southPixels == null ? VoxyMerge.LONG_EMPTY : southPixels[x]);
                    if (hoverOn && biome == hoverBiome) {
                        // 25% of the boundary colour (#00FFCC) over every pixel of the biome
                        int hr = (c >> 16) & 0xFF, hg = (c >> 8) & 0xFF, hb = c & 0xFF;
                        c = (0xFF << 24) | ((hr * 3) / 4 << 16)
                                | (((hg * 3) / 4 + 0xFF / 4) << 8)
                                | ((hb * 3) / 4 + 0xCC / 4);
                    }
                    boolean edge = (east != VoxyMerge.LONG_EMPTY
                            && biome != (int) ((east >>> 53) & 0x1FF))
                            || (south != VoxyMerge.LONG_EMPTY
                            && biome != (int) ((south >>> 53) & 0x1FF));
                    if (edge) {
                        int alpha = ((x + y) & 1) == 0 ? 0xC0 : 0x40;
                        int r = (c >> 16) & 0xFF;
                        int g = (c >> 8) & 0xFF;
                        int b = c & 0xFF;
                        r = (r * (255 - alpha)) / 255;
                        g = (g * (255 - alpha) + 0xFF * alpha) / 255;
                        b = (b * (255 - alpha) + 0xCC * alpha) / 255;
                        c = (0xFF << 24) | (r << 16) | (g << 8) | b;
                    }
                }
            }
            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
            image.setPixelRGBA(i % TILE_PIXELS, i / TILE_PIXELS,
                    ((c >>> 24) << 24) | (b << 16) | (g << 8) | r);
        }
        DynamicTexture dynamic = new DynamicTexture(image);
        if (smoothSampling) dynamic.setFilter(true, false);
        ResourceLocation id = ResourceLocation.fromNamespaceAndPath("voxymap",
                "live_" + tile.tx + "_" + tile.tz + "_" + Math.abs(textureHash));
        if (tile.texture != null) tile.dispose();
        Minecraft.getInstance().getTextureManager().register(id, dynamic);
        clampTileWrap(dynamic.getId());
        tile.texture = id;
        tile.dynamic = dynamic;
        tile.textureEpoch = textureHash;
        tile.textureDirty = false;
        if (TileTrace.enabled()) TileTrace.timed(tile.tx, tile.tz, "texture_done", textureStartNs, "px=" + TILE_PIXELS * TILE_PIXELS);
    }

    /**
     * Forces CLAMP_TO_EDGE on a freshly uploaded tile texture.
     *
     * <p>1.21.1 uploads through {@code TextureUtil.prepareImage}, which only sets mipmap and
     * anisotropy parameters - the wrap mode stays at the GL default REPEAT, and
     * {@code setFilter(true, ...)} only changes MIN/MAG. With linear filtering the bilinear kernel of
     * a border texel therefore wraps around to the opposite edge of the same tile, which drew a 1px
     * seam along every tile border. The 26.2 build samples tiles with an explicit CLAMP_TO_EDGE
     * sampler, which is why only this loader showed the seams.</p>
     */
    private static void clampTileWrap(int textureId) {
        if (textureId <= 0) return;
        GlStateManager._bindTexture(textureId);
        GlStateManager._texParameter(3553, 10242, 33071);   // GL_TEXTURE_2D, WRAP_S, CLAMP_TO_EDGE
        GlStateManager._texParameter(3553, 10243, 33071);   // ...                  WRAP_T
    }

    /** Frees GPU textures but keeps tile pixels/rgb so reopening can re-upload cheaply. */
    public void disposeTextures() {
        for (LiveTile tile : tiles.values()) {
            tile.dispose();
            tile.textureDirty = true;
        }
    }

    /**
     * Access-ordered resident trim. Visible tiles (the set gathered while drawing the current
     * viewport) are pinned; after that the least-recently-accessed tiles are written to .vxt and
     * removed. No viewport distance is used here.
     */
    public void trimResident(int highWater, int lowWater) {
        if (tiles.size() <= highWater) return;
        int target = Math.max(128, lowWater);
        // Second, independent pin: never evict a tile the creation path considers in view
        // (viewport + margin - the same predicate applySection uses to materialise live tiles).
        // At low zoom the visible set can be larger than the resident cap, and a tile the draw loop
        // did not pin this frame must still not be evicted: otherwise it is evicted and re-created
        // (re-read from .vxt / re-decoded) on the next frame, which is the "tiles keep reloading"
        // loop.
        java.util.List<LiveTile> candidates = new java.util.ArrayList<>();
        for (LiveTile tile : tiles.values()) {
            if (visibleTiles.contains(tile)) continue;
            if (liveTileInViewport(tile.tx, tile.tz)) continue;
            long k = key(tile.tx, tile.tz);
            // A pending decode/colour job is still being paid for; evicting now makes its
            // callback write into an orphaned tile and re-request the same tile later.
            if (sourcePending.contains(k) || seedPending.contains(k)
                    || tile.colorPending) continue;
            candidates.add(tile);
        }
        candidates.sort(java.util.Comparator.comparingLong(t -> t.lastAccessFrame));
        int excess = tiles.size() - target;
        for (LiveTile tile : candidates) {
            if (excess-- <= 0) break;
            if (tile.seedEpoch < 0) scheduleSave(tile);
            if (tiles.remove(key(tile.tx, tile.tz), tile)) {
                tile.dispose();
                MapPerf.INSTANCE.evictions.increment();
                contentVersion.incrementAndGet();
                if (TileTrace.enabled()) TileTrace.stage(tile.tx, tile.tz, "evict", "size=" + tiles.size());
                if (tile.seedEpoch < 0) {
                    liveOnlyTileCount.decrementAndGet();
                } else {
                    seedTileCount.decrementAndGet();
                }
            }
        }
        refreshGlobalLandMax();
    }

    public int visibleTileCount() {
        return visibleTiles.size();
    }

    /**
     * Viewport bounds (tile indices: minTx, minTz, maxTx, maxTz) of the tiles drawn in the current
     * texture frame. {@link #beginFrame()} clears the set and {@code textureFor}/{@code pumpFor3D}
     * repopulate it, so callers must be on the render thread and read it between the two.
     *
     * @param out int[4] receiving the bounds
     * @return false when no tile was drawn yet (empty viewport / store without data)
     */
    public boolean visibleTileBounds(int[] out) {
        if (visibleTiles.isEmpty()) return false;
        int minTx = Integer.MAX_VALUE, maxTx = Integer.MIN_VALUE;
        int minTz = Integer.MAX_VALUE, maxTz = Integer.MIN_VALUE;
        for (LiveTile tile : visibleTiles) {
            if (tile.tx < minTx) minTx = tile.tx;
            if (tile.tx > maxTx) maxTx = tile.tx;
            if (tile.tz < minTz) minTz = tile.tz;
            if (tile.tz > maxTz) maxTz = tile.tz;
        }
        out[0] = minTx;
        out[1] = minTz;
        out[2] = maxTx;
        out[3] = maxTz;
        return true;
    }

    public void dispose() {
        resetGeneration.incrementAndGet();
        clearViewportHint();
        synchronized (sourceBacklog) {
            sourceBacklog.clear();
        }
        sourceQueued.clear();
        for (LiveTile tile : tiles.values()) {
            if (tile.seedEpoch < 0) scheduleSave(tile);
            tile.dispose();
        }
        tiles.clear();
        VoxyTileSource src = source;
        source = null;
        if (src != null) src.close();
    }
}







