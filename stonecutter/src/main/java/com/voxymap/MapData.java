package com.voxymap;

import com.github.luben.zstd.Zstd;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

/**
 * Reads the Voxy / SeedGen world storage (RocksDB + ZSTD) and builds a full
 * multi-level relief map as a Minecraft texture.
 *
 * <p>Merging rules (land and water are decided separately):</p>
 * <ul>
 *     <li>surface (top): finest LOD level wins; within a level the highest top wins;
 *         a solid column reaching the section ceiling is a buried slice, not terrain</li>
 *     <li>floor: highest solid anywhere in the column below the surface (sea floor for water)</li>
 *     <li>fallbacks: highest solid when no credible surface exists, then the local median
 *         for interior holes only (the map rim stays empty)</li>
 * </ul>
 */
public final class MapData {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("voxymap");

    public static final MapData INSTANCE = new MapData();

    private static final int VOL = 32 * 32 * 32;
    private static final long LONG_EMPTY = Long.MIN_VALUE;
    private static final int NO_SOLID = -32768;
    private static final int NO_TOP = -32767;
    private static final int BATCH = 2000;
    /**
     * Debug-only: paint unknown (FALLBACK slot 0) surface classes magenta, bypassing shading, so a
     * screenshot can prove a grey patch is a missing mapping rather than legit stone/andesite
     * terrain (those classes are grey too, and hillshade moves every colour).
     */
    private static final boolean DEBUG_FALLBACK = Boolean.getBoolean("voxymap.debugFallback");
    /** Debug-only: reproduce the pre-fix behaviour so before/after runs share one jar. */
    public static final boolean DEBUG_DISABLE_FALLBACK_FIX =
            Boolean.getBoolean("voxymap.debugDisableFallbackFix");
    /**
     * World blocks of empty margin kept around a freshly built snapshot. Newly explored sections
     * landing inside this margin can be merged incrementally instead of forcing a full rebuild.
     */
    private static final long GROW_MARGIN_BLOCKS = 512L;
    /**
     * 8: snapshots keep a 512-block empty margin so edge exploration can stay incremental.
     * 10: {@link VoxyMerge} demotes enclosed water surfaces (water below the column's highest
     * solid) to dry land at the ceiling block, so cached snapshots from v9 still paint cave
     * rivers through mountains.
     * 11: all-air section columns now lock a buried fine surface so a coarse LOD mip cannot raise
     * a shoreline column to a neighbouring hill's height.
     * 12: the 200-colour palette (v7) changed every block slot, so cached snapshots from v11 would
     * still render the old 58-colour mapping.
     * 13: palette v8 (dry foliage) + surface-biome attribution fix changed pixel data again.
     */
    private static final int CACHE_VERSION = 14;
    private static final int FALLBACK_SEA = 63;

    static final class Snapshot {
        final long[] pixels;
        final int width, height;
        final long minWX, minWZ;
        final int pixelBlocks;
        final Map<Integer, String> biomeNames;
        /** identity of this snapshot: the colour cache must belong to the same snapshot */
        final long stamp;

        Snapshot(long[] pixels, int width, int height, long minWX, long minWZ, int pixelBlocks,
                 Map<Integer, String> biomeNames, long stamp) {
            this.pixels = pixels;
            this.width = width;
            this.height = height;
            this.minWX = minWX;
            this.minWZ = minWZ;
            this.pixelBlocks = pixelBlocks;
            this.biomeNames = biomeNames;
            this.stamp = stamp;
        }
    }

    private final ExecutorService pool = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "voxymap-loader");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private final ExecutorService loader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxymap-manager");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /** Small controlled pool: tile colour work does not touch the manager/refresh thread. */
    private final ExecutorService colorPool = Executors.newFixedThreadPool(
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)), r -> {
                Thread t = new Thread(r, "voxymap-color");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
    private final AtomicBoolean requested = new AtomicBoolean();
    /** queued/running tile recolour jobs: live updates use this as backpressure (see LiveTileStore) */
    private final AtomicInteger tileColorInFlight = new AtomicInteger();

    public int tileColorJobsInFlight() {
        return tileColorInFlight.get();
    }

    private volatile Snapshot snap;
    /** per-section value hashes paired with {@link #snap}; null = incremental refresh unavailable */
    private volatile VoxyIndex sectionIndex;
    /** index produced by the current buildPixels() call, moved into sectionIndex on success */
    private volatile VoxyIndex pendingBuiltIndex;
    private volatile NativeImage biomeImage;
    private volatile Identifier biomeTextureId;
    private volatile int[] biomeLabelsFlat = new int[0];
    /** snapshot the label array was computed from: labels must not be reused across a refresh */
    private volatile Snapshot biomeLabelsSnapshot;
    private volatile String style = MapStyles.NAMES[0];
    /** Per-world overlay toggles, persisted in the world's cache sidecar file (see loadUiState). */
    private volatile boolean biomeOverlay;
    private volatile boolean renderDistanceOverlay;
    private volatile boolean contourOverlay;
    /** Per-world visibility of Voxy Map waypoint layers; initialized from the config default once. */
    private volatile boolean showWaypoints;
    private Level uiStateLevel;
    /** Per-world map scale: 1..8 blocks per pixel (1:1 to 1:8). */
    private volatile int mapScale = 1;
    /** Per-world zoom level, restored on reopen when rememberZoom is on. */
    private volatile double zoom = 0.5;
    /** Event-driven overlay tiles for the unified 2D map. */
    private volatile LiveTileStore liveTiles;
    /** storage path the 2D tile store was created for (independent of the global snapshot) */
    private volatile Path tile2dStorage;
    /**
     * Next full section-index rebuild (RocksDB key scan). Expensive, so it is only used as a safety
     * net now: a stale on-disk index after a world change, the live-key dedupe cap, or a 2-minute
     * fallback. Routine freshness while the map is open comes from {@link #tileReopenAtMs}.
     */
    private volatile long tileResyncAtMs;
    /** cheap snapshot refresh (reopen the read-only handle) is due at this time */
    private volatile long tileReopenAtMs;
    /** a live section arrived after the last refresh: the DB snapshot/index may be behind */
    private volatile boolean tileRescanNeeded;
    /**
     * Voxy storages whose on-disk section index has already been checked against the database in
     * this session. A full key scan is only needed the first time a storage is opened (the game may
     * have been closed while Voxy was still writing); coming back from another dimension cannot have
     * changed this dimension's key set, so the scan is skipped there (see {@link #ensure2DStore()}).
     */
    private final Set<Path> storagesSeenThisSession = ConcurrentHashMap.newKeySet();
    /**
     * Tiles touched while the map was closed (or before the mapping table was ready). Only tile
     * keys are stored; the voxels are not copied. Bounded because a long session must not grow.
     */
    private static final int MAX_PENDING_DIRTY_TILES = 8_192;
    private final Set<Long> pendingDirtyTiles = ConcurrentHashMap.newKeySet();
    private volatile boolean pendingDirtyOverflow;
    private volatile long lastTileRescanMs;
    private long lastTileCacheSaveMs;
    private volatile long lastLiveSectionMs;
    /** highest-point colour ramp changes trigger a full tile recolour */
    private int appliedTileRampVersion = -1;
    private long lastTileRampRecolorMs;
    /** water block ids from the last mapping scan, shared with the live section decoder */
    private volatile Set<Long> waterIdsCache = Set.of();
    private volatile boolean waterIdsLoading;
    private volatile boolean waterIdsLoaded;
    /** Identifies the latest id_mappings scan; stale workers may not clear/publish. */
    private long mappingScanId;
    private Path mappingScanStorage;
    /** wall clock when the current id_mappings scan started (decode gate fallback after 5 s). */
    private volatile long mappingScanStartedMs;
    /** throttles symptom-triggered id_mappings reloads (unknown block states in decoded pixels). */
    private volatile long lastMappingReloadMs;
    private volatile boolean fallbackReloadPending;

    /**
     * Immutable rendered colour buffer. The pixels, their dimensions and the epoch are published as
     * one volatile reference: readers (LOD build, 3D rasteriser) never see a new array with stale
     * dimensions, which used to produce an AIOOBE in the background mesh builder.
     */
    private volatile ColorFrame colorFrame;
    /** tile-derived colour buffer used by the 3D rasteriser (avoids per-pixel tile lookups) */
    private volatile ColorFrame tileColorFrame;
    private volatile long lastTileColorFrameNs;
    /** bump when the biome border colour changes: forces the cached texture to rebuild */
    private static final int BIOME_EDGE_VERSION = 2;
    private volatile int biomeEdgeVersion;
    /** biome id -> names loaded from Voxy id_mappings without a global snapshot */
    private volatile Map<Integer, String> tileBiomeNames = Map.of();
    /** pixel-space origin/dimensions of the tile-derived biome overlay texture */
    private volatile int biomeTextureMinWX, biomeTextureMinWZ, biomeTextureWidth, biomeTextureHeight;
    /** avoid submitting a failing snapshot build on every frame when the tile extent is too large */
    private volatile long nextTileBiomeAttemptMs;
    private int biomeContentVersion = -1;
    private long lastBiomeRefreshMs;
    private int biomeBuildGeneration;
    /** viewport (map pixels) the current biome snapshot was built for */
    private int biomeViewCenterPxX, biomeViewCenterPzX, biomeViewHalfW, biomeViewHalfH;
    private int biomeLabelsViewCenterPxX, biomeLabelsViewCenterPzX, biomeLabelsViewHalfW, biomeLabelsViewHalfH;
    /**
     * Label builds are position-only: the flat {@code int[]} triples are the product and the pixel
     * snapshot is only a build input. Publishing a full-map snapshot here used to pin a whole-map
     * {@code long[]} (256 MB at the old 32M px cap) for the entire session, so the completed build
     * only publishes a token (ready flag + version) now and lets the snapshot be collected.
     */
    private volatile boolean biomeLabelsGlobalReady;
    private volatile int biomeLabelsGlobalVersion = -1;
    /** viewport-fallback label set: built from a bounded region when the whole store is too big */
    private volatile boolean biomeLabelsRegionReady;
    private volatile int biomeLabelsRegionVersion = -1;
    /** render thread only: scratch for {@link LiveTileStore#visibleTileBounds(int[])} */
    private final int[] biomeViewportBounds = new int[4];
    /** backoff for the whole-store label build (kept separate from the viewport path backoff) */
    private volatile long nextBiomeFullAttemptMs;
    /** throttle for label rebuilds (labels are background information; no need for per-frame work) */
    private long lastBiomeLabelBuildMs;
    /**
     * Upper bound for the pixels one label build may materialise. A build costs ~8 B/px for the
     * snapshot plus ~10 B/px of scratch inside {@link #buildBiomeLabels(Snapshot)} (plus the
     * region-size queue), i.e. roughly 18 B/px, so 6M px caps a build at ~110 MB transient and
     * nothing stays referenced afterwards. The old whole-map path allowed 32M px (~0.8-1.1 GB
     * peak) which could exhaust a default 2 GB client heap.
     */
    private static final long BIOME_LABEL_MAX_PIXELS = 6_000_000L;
    /** Viewport fallback: the region centre is quantised to this world-pixel cell. */
    private static final int BIOME_LABEL_VIEW_CELL_PX = 1024;
    /** Label rebuilds are throttled to this interval; labels do not need per-frame updates. */
    private static final long BIOME_LABEL_BUILD_INTERVAL_MS = 400L;
    /** Optional override from the screen: when false no label build is started at all. */
    private volatile boolean biomeLabelsWanted = true;
    private long lastBiomeViewBuildMs;
    private final AtomicBoolean buildingBiome = new AtomicBoolean();
    private volatile boolean loading;
    private volatile boolean styleChanging;
    /** A colour rerender was requested while another one was in flight. */
    private volatile boolean colorRerenderQueued;
    private volatile long styleChangeStartMs;
    /** last 3D view mode for this world (per-world ui state) */
    private volatile boolean view3d;
    /** remembered orbit camera (per-world ui state) */
    private volatile float view3dYaw = (float) Math.toRadians(45);
    private volatile float view3dPitch = (float) Math.toRadians(-50);
    private volatile float view3dDistance = 1500f;
    private volatile boolean view3dCameraSaved;
    private volatile int progress = -1;
    private volatile String error = "";
    /** non-zero while the "map too large" warning dialog should be shown */
    public volatile long oversizePixels;
    public volatile long oversizeLimit;
    public volatile int oversizeSafePixelBlocks;
    /** 0 = derive from mapScale, >0 = forced grid (safe mode), -1 = force the oversized grid */
    private volatile int pixelBlocksOverride;
    private volatile boolean allowOversize;
    private volatile Path lastStorage;

    /** Last storage id logged by findStorage(), to log once per world instead of every frame. */
    private static volatile String loggedStorageId;
    /** World the current snapshot was built from, used to reuse it when rejoining that world. */
    private volatile Path snapStorage;
    /** Palette the current colour frame was rendered with. */
    private volatile String lastRenderedStyle;
    private boolean styleInitialized;
    private boolean initialRefreshDone;
    /** Bumped whenever the client leaves/joins a world, so stale build results can be dropped. */
    private volatile int worldEpoch;
    /** temporary override for the contour setting (the 3D view hides them); null = use config */
    public static volatile Boolean contourOverride;
    /** bumped on every texture upload request; stale async builds compare against it */
    /** 3D view: skip building biome labels during colour renders */
    public volatile boolean skipBiomeLabels;

    /** set when the last map build/render ran out of heap (shown as a hint instead of a raw error) */
    public volatile boolean outOfMemory;

    /** diagnostics for the debug overlay: duration/mode of the last refresh */
    public volatile long lastRefreshMs;
    public volatile int lastChangedSections;
    public volatile boolean lastRefreshIncremental;
    /** successful incremental refreshes since the last full rebuild (periodic calibration) */
    private volatile int incrementalRefreshCount;

    // ------------------------------------------------------ refresh lanes
    /** true while the map screen is the current screen */
    private volatile boolean mapOpen;
    private volatile long mapClosedAtMs;
    /** incremented to cancel whatever refresh is currently running */
    private final java.util.concurrent.atomic.AtomicLong refreshToken =
            new java.util.concurrent.atomic.AtomicLong();
    /** token of the job that is currently allowed to publish; 0 = none */
    private volatile long activeRefreshToken;
    /** token used by renderColor/colorize to stop early when the map closes */
    private volatile long renderToken;

    private static long currentRenderToken() {
        Long local = tileRenderToken.get();
        if (local != null) return local;
        MapData data = INSTANCE;
        return data == null ? 0L : data.renderToken;
    }
    /** background lane state */
    private volatile boolean gentleActive;
    /** a full rebuild is required before the map can become fresh again */
    private volatile boolean needsFast;
    private volatile long lastGentleStartMs;
    private volatile String gentleStage = "";
    /** nearest unexplored cells / time-fallback state */
    private volatile boolean frontierNear;
    private long lastFrontierProbeMs;
    private long frontierBackoffUntil;
    private int frontierStall;
    /** gentle lane published colours while the map was closed: refresh the GPU texture on open */
    private volatile boolean gentlePublished;
    /** wall clock of the last committed snapshot (fast or gentle) */
    private volatile long lastSnapshotWallMs;
    /** true while the asynchronous open-map freshness probe is running */
    private final java.util.concurrent.atomic.AtomicBoolean openProbeActive =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** the map was opened while a refresh was still finishing */
    private volatile boolean openRefreshPending;
    /** player stillness / teleport tracking for the gentle lane */
    private double lastPlayerX = Double.NaN, lastPlayerZ = Double.NaN;
    private long stillSinceMs;
    private long teleportUntilMs;

    private long sessionStartMs;
    /** debounces automatic refreshes so a failing rebuild cannot restart every tick */
    private long lastAutoRefreshMs;
    private double lastUpdateX = Double.NaN, lastUpdateZ = Double.NaN;
    /** teleported while the map is open: the visible rectangle may now be far from the player */
    private volatile boolean teleportRefreshPending;

    private MapData() {
    }

    /** Immutable rendered colour buffer, published as one object (see {@link #colorFrame}). */
    public static final class ColorFrame {
        public final int[] rgb;
        public final int width;
        public final int height;
        public final int epoch;

        ColorFrame(int[] rgb, int width, int height, int epoch) {
            this.rgb = rgb;
            this.width = width;
            this.height = height;
            this.epoch = epoch;
        }
    }

    // ------------------------------------------------------------- state

    /** What started a refresh; used by the optional chat report only. */
    public enum RefreshTrigger {
        AUTO_DISTANCE, OPEN_AFTER_TRAVEL, OPEN_MAP, MANUAL_BUTTON, MANUAL_DIALOG,
        RETRY_SAFE, RETRY_FORCE, INITIAL_TIMER, INTERNAL
    }

    /** Aggregated data for one optional chat report (debugRefreshChat). */
    private static final class RefreshReport {
        final RefreshTrigger trigger;
        String fallbackNote;
        String mode = "full";
        boolean noChange;
        boolean fullFallback;
        boolean cancelled;
        String error = "";
        int totalSections;
        int changed;
        int removed;
        int dirtyW, dirtyH;
        int contourDiff;
        long scanMs, mergeMs, colorMs;
        long cacheVxmMs, cacheVxcMs, cacheVxiMs;
        long totalMs;
        String colorMode = "-";
        String colorFallback = "";

        RefreshReport(RefreshTrigger trigger, String fallbackNote) {
            this.trigger = trigger;
            this.fallbackNote = fallbackNote == null ? "" : fallbackNote;
        }

        void emit() {
            if (!RefreshDebug.enabled()) return;
            if (cancelled) return;
            String trig = trigger.name().toLowerCase(java.util.Locale.ROOT);
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / 1048576L;
            long maxMb = rt.maxMemory() / 1048576L;
            if (!error.isEmpty()) {
                RefreshDebug.chat(trig + "/" + mode + " failed: " + error, ChatFormatting.RED);
                return;
            }
            if (noChange) {
                RefreshDebug.chat(trig + "/incremental skipped: no DB writes since last scan ("
                        + scanMs + "ms)", ChatFormatting.GRAY);
                return;
            }
            if (mode.equals("incremental")) {
                if (fullFallback) {
                    RefreshDebug.chat(trig + "/incremental aborted: "
                            + (fallbackNote.isEmpty() ? "not suitable" : fallbackNote) + " -> full rebuild",
                            ChatFormatting.YELLOW);
                    return;
                }
                double pct = totalSections > 0 ? changed * 100.0 / totalSections : 0;
                String color = colorMode + (colorFallback.isEmpty() ? "" : " (" + colorFallback + ")");
                RefreshDebug.chat(String.format(java.util.Locale.ROOT,
                                "%s/incremental | changed=%d/%d (%.1f%%) | dirty=%dx%d | color=%s | total=%dms | heap=%d/%dMB",
                                trig, changed, totalSections, pct, dirtyW, dirtyH, color, totalMs, usedMb, maxMb),
                        ChatFormatting.GRAY);
                if (RefreshDebug.verbose()) {
                    RefreshDebug.chat("scan: sections=" + totalSections + " changed=" + changed
                            + " removed=" + removed + " scan=" + scanMs + "ms", ChatFormatting.DARK_GRAY);
                    RefreshDebug.chat("merge: decoded=" + changed + " merge=" + mergeMs + "ms",
                            ChatFormatting.DARK_GRAY);
                    RefreshDebug.chat("color: mode=" + color + " contourDiff=" + contourDiff
                            + " color=" + colorMs + "ms", ChatFormatting.DARK_GRAY);
                    RefreshDebug.chat("caches: vxm=" + cacheVxmMs + "ms vxc=" + cacheVxcMs
                            + "ms vxi=" + cacheVxiMs + "ms", ChatFormatting.DARK_GRAY);
                }
            } else {
                String suffix = fallbackNote.isEmpty() ? "" : " (after fallback: " + fallbackNote + ")";
                RefreshDebug.chat(String.format(java.util.Locale.ROOT,
                                "%s/%s | sections=%d%s | total=%dms | heap=%d/%dMB",
                                trig, mode, totalSections, suffix, totalMs, usedMb, maxMb), ChatFormatting.GRAY);
                if (RefreshDebug.verbose()) {
                    RefreshDebug.chat("caches: vxm=" + cacheVxmMs + "ms vxc=" + cacheVxcMs
                            + "ms vxi=" + cacheVxiMs + "ms", ChatFormatting.DARK_GRAY);
                }
            }
        }
    }

    public boolean isLoading() {
        return loading;
    }

    public int getProgress() {
        return Math.max(0, Math.min(100, progress));
    }

    public boolean isStyleChanging() {
        return styleChanging;
    }

    public String getError() {
        return error;
    }

    public String getStyle() {
        return style;
    }

    

    

    

    

    public Identifier getBiomeTexture() {
        return biomeTextureId;
    }

    /** Biome label positions as flat triples: {mapX, mapZ, biomeId} per label. */
    public int[] getBiomeLabelsFlat() {
        return biomeLabelsFlat;
    }

    public String getBiomeName(int biomeId) {
        Snapshot s = snap;
        if (s != null) return s.biomeNames.get(biomeId);
        return tileBiomeNames.get(biomeId);
    }

    private final java.util.Map<Integer, String> biomeKeyCache = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Translation key for a biome ("biome.minecraft.ocean") or "" when none exists.
     * Modded biome entries in the Voxy id table often lost their namespace, so the
     * client biome registry is used to restore it by path.
     */
    public String getBiomeTranslationKey(int biomeId) {
        String cached = biomeKeyCache.get(biomeId);
        if (cached != null) return cached;
        String name = getBiomeName(biomeId);
        if (name == null) {
            biomeKeyCache.put(biomeId, "");
            return "";
        }
        String path = name.replaceAll("^[:.]+", "");
        String key = null;
        if (!name.startsWith(":")) {
            key = "biome." + name.replace(':', '.');
        } else {
            var level = Minecraft.getInstance().level;
            if (level != null) {
                var registry = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME);
                for (Identifier rl : registry.keySet()) {
                    if (rl.getPath().equals(path)) {
                        key = "biome." + rl.getNamespace() + "." + rl.getPath();
                        break;
                    }
                }
            }
        }
        biomeKeyCache.put(biomeId, key == null ? "" : key);
        return key == null ? "" : key;
    }

    /** Pretty fallback name for a biome without any translation. */
    public String getBiomeFallbackName(int biomeId) {
        String name = getBiomeName(biomeId);
        if (name == null) return null;
        String path = name.replaceAll("^[:.]+", "");
        return path.isEmpty() ? name : path;
    }

    public void invalidateBiomeKeyCache() {
        biomeKeyCache.clear();
    }

    public boolean isReady() {
        return liveTiles != null;
    }

    /** True when the unified 2D renderer is the active map path. */
    public boolean isTile2DMode() {
        // The unified tile renderer is now the only 2D map path. The legacy texture/grid path is
        // retained only for reference and is unreachable from the client map.
        return true;
    }

    public int getMapWidth() {
        return getRenderWidthPx();
    }

    public int getPixelBlocks() {
        LiveTileStore live = liveTiles;
        return live != null ? live.pixelBlocks() : effectivePixelBlocks();
    }

    public int getMapHeight() {
        return getRenderHeightPx();
    }

    public long getMinWX() {
        LiveTileStore live = liveTiles;
        return live != null ? live.minWX() : 0;
    }

    public long getMinWZ() {
        LiveTileStore live = liveTiles;
        return live != null ? live.minWZ() : 0;
    }

    /** World bounds used by the 3D mesh: the union of the base snapshot and existing live tiles. */
    public long getRenderMinWX() {
        Snapshot s = snap;
        LiveTileStore live = liveTiles;
        long min = s == null ? 0 : s.minWX;
        if (live != null && live.hasBounds()) {
            min = Math.min(min, live.tileMinWX(live.minTileX()));
        }
        return min;
    }

    public long getRenderMinWZ() {
        Snapshot s = snap;
        LiveTileStore live = liveTiles;
        long min = s == null ? 0 : s.minWZ;
        if (live != null && live.hasBounds()) {
            min = Math.min(min, live.tileMinWZ(live.minTileZ()));
        }
        return min;
    }

    public int getRenderWidthPx() {
        Snapshot s = snap;
        int pb = getPixelBlocks();
        long min = getRenderMinWX();
        long max = s == null ? min : s.minWX + (long) s.width * s.pixelBlocks;
        LiveTileStore live = liveTiles;
        if (live != null && live.hasBounds()) {
            max = Math.max(max, live.tileMinWX(live.maxTileX() + 1));
        }
        return (int) Math.max(1, (max - min + pb - 1) / pb);
    }

    public int getRenderHeightPx() {
        Snapshot s = snap;
        int pb = getPixelBlocks();
        long min = getRenderMinWZ();
        long max = s == null ? min : s.minWZ + (long) s.height * s.pixelBlocks;
        LiveTileStore live = liveTiles;
        if (live != null && live.hasBounds()) {
            max = Math.max(max, live.tileMinWZ(live.maxTileZ() + 1));
        }
        return (int) Math.max(1, (max - min + pb - 1) / pb);
    }

    /** Ground height at a world position, or sea level when unknown. */
    public int heightAt(int worldX, int worldZ) {
        long p = livePackedAt(worldX, worldZ);
        if (p == LONG_EMPTY) {
            Snapshot s = snap;
            if (s == null) return seaLevel();
            int gx = (int) Math.floorDiv((long) worldX - s.minWX, s.pixelBlocks);
            int gz = (int) Math.floorDiv((long) worldZ - s.minWZ, s.pixelBlocks);
            if (gx < 0 || gx >= s.width || gz < 0 || gz >= s.height) return seaLevel();
            p = s.pixels[gz * s.width + gx];
        }
        if (p == LONG_EMPTY) return seaLevel();
        int top = (int) ((p >>> 24) & 0xFFFF) - 32768;
        int floor = (int) (p & 0xFFFF) - 32768;
        if (top == NO_TOP) return floor != NO_SOLID ? floor : seaLevel();
        return SurfaceClassTable.INSTANCE.adjustedTop(p, top);
    }


    /**
     * Top-face ("surface") Y at a world position: the water surface for water columns and the top
     * face of the highest solid block for land. This is the coordinate a player standing there would
     * report (their feet Y), unlike {@link #heightAt} which returns the top block's own Y (its bottom
     * face). The 3D mesh, picking, cursor readout and teleport/waypoint actions all use this
     * convention so land and water agree.
     */
    public int surfaceYAt(int worldX, int worldZ) {
        if (isEmptyAt(worldX, worldZ)) return seaLevel();
        // heightAt() is the highest non-air block Y. Every column (land and water alike) is drawn
        // at its top face, i.e. +1. The old code forced every water column to seaLevel(), which is
        // wrong for lakes/rivers that are not at sea level (e.g. a river surface at y=59 showing 63).
        return heightAt(worldX, worldZ) + 1;
    }

    /** True when the map snapshot has no data at this position (unexplored). */
    public boolean isEmptyAt(int worldX, int worldZ) {
        Snapshot s = snap;
        long p = livePackedAt(worldX, worldZ);
        if (p == LONG_EMPTY) {
            if (s == null) return true;
            int gx = (int) Math.floorDiv((long) worldX - s.minWX, s.pixelBlocks);
            int gz = (int) Math.floorDiv((long) worldZ - s.minWZ, s.pixelBlocks);
            if (gx < 0 || gx >= s.width || gz < 0 || gz >= s.height) return true;
            p = s.pixels[gz * s.width + gx];
        }
        if (p == LONG_EMPTY) return true;
        // a column whose only data is a buried, top-less section is drawn as transparent by the 2D
        // renderer; treat it as empty here too so the 3D mesh does not add black sea-level triangles
        int top = (int) ((p >>> 24) & 0xFFFF) - 32768;
        int floor = (int) (p & 0xFFFF) - 32768;
        return top == NO_TOP && floor == NO_SOLID;
    }

    /** True when the top of the column at this position is water. */
    public boolean isWaterAt(int worldX, int worldZ) {
        long p = livePackedAt(worldX, worldZ);
        if (p == LONG_EMPTY) {
            Snapshot s = snap;
            if (s == null) return false;
            int gx = (int) Math.floorDiv((long) worldX - s.minWX, s.pixelBlocks);
            int gz = (int) Math.floorDiv((long) worldZ - s.minWZ, s.pixelBlocks);
            if (gx < 0 || gx >= s.width || gz < 0 || gz >= s.height) return false;
            p = s.pixels[gz * s.width + gx];
        }
        return p != LONG_EMPTY && (p & (1L << 52)) != 0;
    }

    /**
     * Packed column from the unified tile store when it already has that tile. This lets hover,
     * labels and the 3D mesh use live-updated data while the global snapshot is still the seed.
     */
    private long livePackedAt(int worldX, int worldZ) {
        LiveTileStore.LiveTile tile = liveTileAt(worldX, worldZ);
        if (tile == null) return LONG_EMPTY;
        LiveTileStore store = liveTiles;
        int tx = store.tileIndexX(worldX);
        int tz = store.tileIndexZ(worldZ);
        long px = Math.floorDiv((long) worldX - store.minWX(), store.pixelBlocks());
        long pz = Math.floorDiv((long) worldZ - store.minWZ(), store.pixelBlocks());
        int lx = (int) (px - (long) tx * LiveTileStore.TILE_PIXELS);
        int lz = (int) (pz - (long) tz * LiveTileStore.TILE_PIXELS);
        if (lx < 0 || lx >= LiveTileStore.TILE_PIXELS || lz < 0 || lz >= LiveTileStore.TILE_PIXELS) {
            return LONG_EMPTY;
        }
        return tile.pixels[lz * LiveTileStore.TILE_PIXELS + lx];
    }

    private LiveTileStore.LiveTile liveTileAt(int worldX, int worldZ) {
        LiveTileStore store = liveTiles;
        if (store == null) return null;
        int tx = store.tileIndexX(worldX);
        int tz = store.tileIndexZ(worldZ);
        long key = ((long) tx << 32) ^ (tz & 0xFFFFFFFFL)
                ^ ((long) System.identityHashCode(store) << 1);
        Object[] cache = LIVE_QUERY_CACHE.get();
        if ((Long) cache[0] != key) {
            cache[0] = key;
            cache[1] = store.get(tx, tz);
        }
        return (LiveTileStore.LiveTile) cache[1];
    }

    /**
     * Always 0 on the tile path (the only 2D path): tile colours use version-based invalidation
     * inside {@link LiveTileStore}, and feeding a live content counter into the tile style hash
     * would make every tile texture stale on every frame.
     */
    public int getColorEpoch() {
        return 0;
    }

    /** Dynamic revision of tile data/colours, used only by the 3D mesh rebuild check. */
    public int getMeshEpoch() {
        LiveTileStore live = liveTiles;
        return live == null ? 0 : live.contentVersion() * 31 + live.rampVersion() * 7 + live.colorVersion();
    }

    /** The colour buffer together with the dimensions it was rendered at (null before first render). */
    public ColorFrame getColorFrame() {
        return tileColorFrame();
    }

    /**
     * Composes the loaded tile colours into one render-bounds buffer. The software 3D rasteriser
     * samples this array directly; per-pixel tile lookups made the tile-based 3D view much slower
     * than the old snapshot path.
     */
    private synchronized ColorFrame tileColorFrame() {
        int epoch = getMeshEpoch();
        ColorFrame cached = tileColorFrame;
        if (cached != null && cached.epoch == epoch) return cached;
        long now = System.nanoTime();
        // During progressive 3D loading every tile completion changes the epoch; recomposing the
        // whole render-bounds buffer every frame would stall the view. Refresh it at most 5x/s.
        if (cached != null && now - lastTileColorFrameNs < 200_000_000L) return cached;
        lastTileColorFrameNs = now;
        long composeStart = System.nanoTime();
        LiveTileStore live = liveTiles;
        if (live == null || !live.hasBounds()) return null;
        int w = getRenderWidthPx();
        int h = getRenderHeightPx();
        if (w <= 0 || h <= 0 || (long) w * h > 64_000_000L) return null;
        long minWX = getRenderMinWX();
        long minWZ = getRenderMinWZ();
        int pb = Math.max(1, getPixelBlocks());
        int[] rgb = new int[w * h];
        for (LiveTileStore.LiveTile tile : live.tilesView()) {
            int[] src = tile.rgb;
            if (src == null) continue;
            int ox = (int) Math.floorDiv(tile.minWX - minWX, pb);
            int oz = (int) Math.floorDiv(tile.minWZ - minWZ, pb);
            int x0 = Math.max(0, ox);
            int z0 = Math.max(0, oz);
            int x1 = Math.min(w, ox + LiveTileStore.TILE_PIXELS);
            int z1 = Math.min(h, oz + LiveTileStore.TILE_PIXELS);
            if (x0 >= x1 || z0 >= z1) continue;
            for (int z = z0; z < z1; z++) {
                System.arraycopy(src, (z - oz) * LiveTileStore.TILE_PIXELS + (x0 - ox),
                        rgb, z * w + x0, x1 - x0);
            }
        }
        ColorFrame frame = new ColorFrame(rgb, w, h, epoch);
        tileColorFrame = frame;
        MapPerf.INSTANCE.colorFrameBuilt(System.nanoTime() - composeStart, w * h);
        return frame;
    }

    public void clearTileColorFrame() {
        tileColorFrame = null;
        lastTileColorFrameNs = 0L;
    }

    /** Rendered RGB colour at a map pixel (0 when no data yet). */
    public int getRgbAt(int mapX, int mapZ) {
        int wx = (int) (getMinWX() + (long) mapX * getPixelBlocks());
        int wz = (int) (getMinWZ() + (long) mapZ * getPixelBlocks());
        return getRgbAtWorld(wx, wz);
    }

    /** Rendered RGB at a world coordinate, preferring the unified tile colour when available. */
    public int getRgbAtWorld(int worldX, int worldZ) {
        LiveTileStore store = liveTiles;
        if (store != null) {
            LiveTileStore.LiveTile tile = liveTileAt(worldX, worldZ);
            if (tile != null && tile.rgb != null) {
                int tx = store.tileIndexX(worldX);
                int tz = store.tileIndexZ(worldZ);
                long px = Math.floorDiv((long) worldX - store.minWX(), store.pixelBlocks());
                long pz = Math.floorDiv((long) worldZ - store.minWZ(), store.pixelBlocks());
                int lx = (int) (px - (long) tx * LiveTileStore.TILE_PIXELS);
                int lz = (int) (pz - (long) tz * LiveTileStore.TILE_PIXELS);
                if (lx >= 0 && lx < LiveTileStore.TILE_PIXELS
                        && lz >= 0 && lz < LiveTileStore.TILE_PIXELS) {
                    int c = tile.rgb[lz * LiveTileStore.TILE_PIXELS + lx];
                    if ((c >>> 24) != 0) return c;
                }
            }
        }
        Snapshot s = snap;
        ColorFrame f = colorFrame;
        if (s == null || f == null || f.width <= 0 || f.height <= 0) return 0;
        int gx = (int) Math.floorDiv((long) worldX - s.minWX, s.pixelBlocks);
        int gz = (int) Math.floorDiv((long) worldZ - s.minWZ, s.pixelBlocks);
        if (gx < 0 || gz < 0 || gx >= f.width || gz >= f.height) return 0;
        return f.rgb[gz * f.width + gx];
    }

    /** Biome id at a world position, or -1 when unknown. */
    public int biomeAt(int worldX, int worldZ) {
        Snapshot s = snap;
        long p = livePackedAt(worldX, worldZ);
        if (p == LONG_EMPTY) {
            if (s == null) return -1;
            int gx = (int) Math.floorDiv((long) worldX - s.minWX, s.pixelBlocks);
            int gz = (int) Math.floorDiv((long) worldZ - s.minWZ, s.pixelBlocks);
            if (gx < 0 || gx >= s.width || gz < 0 || gz >= s.height) return -1;
            p = s.pixels[gz * s.width + gx];
        }
        if (p == LONG_EMPTY) return -1;
        return (int) ((p >>> 53) & 0x1FF);
    }

    /**
     * True for the dimensions the map draws: the vanilla three. A modded dimension is deliberately
     * excluded - the Nether/End rules (roof, void) are baked into the decode path and an arbitrary
     * dimension would render as a misread surface or a flat plate.
     */
    public static boolean isMapDimension(Level level) {
        if (level == null) return true;
        return level.dimension() == Level.OVERWORLD || level.dimension() == Level.NETHER
                || level.dimension() == Level.END;
    }

    /** True for the dimensions whose Voxy store the map knows how to draw. */
    public boolean isMapDimension() {
        return isMapDimension(Minecraft.getInstance().level);
    }

    /**
     * Key of the built-in waypoint book for the current save+dimension. Reuses Voxy's world id
     * (the same id that names the per-dimension storage), so overworld/nether/end each keep their
     * own waypoints. Falls back to the resolved storage directory name, then to the dimension id
     * when Voxy or its storage is unavailable.
     */
    public static String waypointWorldKey() {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) return null;
        String base = legacyWaypointWorldKey();
        if (base == null) return null;
        // Voxy's world id is derived from the world seed + dimension only. Two saves created from
        // the same seed therefore share it, so built-in waypoints must also carry a save/server
        // scope or they would appear in (and be overwritten by) each other.
        String scope;
        try {
            if (mc.getSingleplayerServer() != null) {
                Path root = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
                scope = "save:" + root;
            } else if (mc.getConnection() != null && mc.getConnection().getServerData() != null) {
                var info = mc.getConnection().getServerData();
                scope = "server:" + (info.isRealm() ? "realms:" : "") + (info.ip == null ? "" : info.ip);
            } else {
                scope = "unknown-save";
            }
        } catch (Throwable t) {
            scope = "unknown-save";
        }
        return scope + "|" + base;
    }

    /**
     * The pre-scope built-in waypoint key (Voxy world id, or its historical storage/dimension
     * fallback). Used only once to copy an existing save's waypoint book to its scoped location.
     */
    public static String legacyWaypointWorldKey() {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) return null;
        String id = VoxyWorldId.of(level);
        if (id != null && !id.isEmpty()) return id;
        Path last = INSTANCE.lastStorage;
        if (last != null && last.getParent() != null && last.getParent().getFileName() != null) {
            String name = last.getParent().getFileName().toString();
            if (!name.isEmpty()) return "storage-" + name;
        }
        return "dim-" + level.dimension();
    }

    /**
     * Per-dimension decoding rules.
     *
     * <p>The overworld wants its true surface, so a solid column that reaches a section ceiling is a
     * buried slice ({@code buriedRule}). The nether has a bedrock roof above the playable space, so a
     * naive "highest solid" would draw that roof as a flat plate. Instead {@code skipCeiling} drops the
     * contiguous solid cap at the top of a column and takes the first solid below the first air gap:
     * the roof, the netherrack under it and the cave ceilings above the surface all disappear, and the
     * terrain the player actually walks on becomes the top.</p>
     * <p>{@code skipCeiling} is only a signal now: the Nether's visible height is computed by
     * {@link NetherRoof} over the whole column, because a per-section decoder cannot see the stack
     * above it. The {@code skipCeiling} branch in {@link #decodeSection} is kept for the legacy
     * snapshot path, which the client no longer drives.</p>
     */
    public static final class DimensionRules {
        final boolean buriedRule;
        final boolean skipCeiling;
        final boolean voidLock;

        private DimensionRules(boolean buriedRule, boolean skipCeiling, boolean voidLock) {
            this.buriedRule = buriedRule;
            this.skipCeiling = skipCeiling;
            this.voidLock = voidLock;
        }

        static final DimensionRules SURFACE = new DimensionRules(true, false, false);
        static final DimensionRules NETHER = new DimensionRules(false, true, false);
        static final DimensionRules END = new DimensionRules(true, false, true);
    }

    private static volatile DimensionRules dimensionRules = DimensionRules.SURFACE;

    /** Level the cached rules belong to: rules are re-checked lazily on every use. */
    private static volatile Level rulesLevel;

    /**
     * Rules for decoding/merging sections of the dimension that is loaded now.
     *
     * <p>Refreshed lazily instead of relying on {@link #tick()}: a dimension change can start a
     * build, a live-section decode or a 3D tile build before the next tick, and those paths would
     * otherwise decode with the previous dimension's rules (the nether kept its ceiling on part of
     * the map that way).</p>
     */
    public static DimensionRules dimensionRules() {
        Level level = Minecraft.getInstance().level;
        if (level != rulesLevel) {
            rulesLevel = level;
            refreshDimensionRules();
        }
        return dimensionRules;
    }

    private static void refreshDimensionRules() {
        Level level = Minecraft.getInstance().level;
        DimensionRules want = level == null ? DimensionRules.SURFACE
                : level.dimension() == Level.NETHER ? DimensionRules.NETHER
                : level.dimension() == Level.END ? DimensionRules.END
                : DimensionRules.SURFACE;
        VoxyMerge.setVoidLockEnabled(want.voidLock);
        if (want != dimensionRules) dimensionRules = want;
    }


    /** Sea level: read from the world so terrain mods are handled automatically. */
    public int seaLevel() {        if (VoxyMapConfig.AUTO_SEA_LEVEL.get()) {
            var level = Minecraft.getInstance().level;
            if (level != null) return level.getSeaLevel();
            return FALLBACK_SEA;
        }
        return VoxyMapConfig.SEA_LEVEL_OVERRIDE.get();
    }

    // ------------------------------------------------------- per-world UI state

    public boolean isBiomeOverlay() {
        return biomeOverlay;
    }

    public boolean isRenderDistanceOverlay() {
        return renderDistanceOverlay;
    }

    public boolean isContourOverlay() {
        return contourOverlay;
    }

    /** Effective contour visibility (the 3D auto-hide override wins; the button shows this). */
    public boolean isContourEffective() {
        return contourOverride != null ? contourOverride : contourOverlay;
    }

    /**
     * Session-only contour override used while auto-hide-contours-3D is active. Does NOT touch the
     * saved per-world overlay state, so toggling contours inside 3D is never persisted.
     */
    public void setTemporaryContour(boolean value) {
        if (Boolean.valueOf(value).equals(contourOverride)) return;
        contourOverride = value;
        invalidateLiveColorsNow();
        requestColorRerender();
    }

    /**
     * Invalidates the live tile colours immediately. In 3D mode the map is rendered from the live
     * tile store, so a contour/display-option change must reach that store even if the async colour
     * path below would rebuild it.
     */
    private void invalidateLiveColorsNow() {
        LiveTileStore live = liveTiles;
        if (live != null) live.invalidateAllColors();
    }

    /** Contour lines are a per-world overlay now (bottom-left button), persisted in state.properties. */
    public void setContourOverlay(boolean value) {
        if (value == contourOverlay) return;
        contourOverlay = value;
        saveUiState();
        invalidateLiveColorsNow();
        requestColorRerender();
    }

    /** Whether the current world shows Voxy Map waypoint layers (per-world, persisted). */
    public boolean showWaypoints() {
        return showWaypoints;
    }

    /** Toggles the Voxy Map waypoint layers for the current world only and persists state.properties. */
    public void setShowWaypoints(boolean value) {
        if (showWaypoints == value) return;
        showWaypoints = value;
        saveUiState();
    }

    public void setBiomeOverlay(boolean value) {
        if (value && !biomeOverlay && isTile2DMode()) {
            invalidateTileBiomeCache();
            LiveTileStore store = liveTiles;
            biomeContentVersion = store == null ? -1 : store.contentVersion();
            lastBiomeRefreshMs = System.currentTimeMillis();
        } else if (!value && biomeOverlay) {
            // switching the overlay off has no cached texture/label to reuse: drop them so the
            // whole-store snapshot and the label array are not kept while the overlay is off (M2)
            clearBiomeLabels();
        }
        biomeOverlay = value;
        saveUiState();
    }

    public void setRenderDistanceOverlay(boolean value) {
        renderDistanceOverlay = value;
        saveUiState();
    }

    /** The contour visibility used by the colour pipeline (3D auto-hide override wins). */
    private boolean effectiveContours() {
        return isContourEffective();
    }
    /** Blocks per pixel for the current world: 1 (1:1, sharpest) .. 8 (1:8, coarsest). */
    public double getZoom() {
        return zoom;
    }

    public void setZoom(double value) {
        zoom = Math.max(0.04, Math.min(8.0, value));
        saveUiState();
    }

    public int getMapScale() {
        return mapScale;
    }

    public void setMapScale(int value) {
        mapScale = Math.max(1, Math.min(8, value));
        pixelBlocksOverride = 0;
        allowOversize = false;
        saveUiState();
    }

    private int effectivePixelBlocks() {
        if (pixelBlocksOverride > 0) return pixelBlocksOverride;
        return Math.max(1, Math.min(8, mapScale));
    }

    /** Sidecar file next to the world cache: {@code <storage-hash>.state}. */
    private static Path uiStateFile(Path storage) {
        return worldCacheDir(storage).resolve("state.properties");
    }

    /**
     * Different worlds want different palettes and overlays, so the UI state is stored next to that
     * world's cache and restored when the world is opened. Falls back to the configured defaults
     * when the world has no state file yet.
     */
    private void loadUiState() {
        Path storage = lastStorage;
        if (storage != null) {
            Path file = uiStateFile(storage);
            if (Files.isRegularFile(file)) {
                try (InputStream in = Files.newInputStream(file)) {
                    Properties props = new Properties();
                    props.load(in);
                    String savedStyle = props.getProperty("style");
                    if (savedStyle != null) {
                        for (String name : MapStyles.NAMES) {
                            if (name.equals(savedStyle)) {
                                style = name;
                                break;
                            }
                        }
                    }
                    String biomes = props.getProperty("biomes");
                    if (biomes != null) biomeOverlay = Boolean.parseBoolean(biomes);
                    String distance = props.getProperty("renderDistance");
                    if (distance != null) renderDistanceOverlay = Boolean.parseBoolean(distance);
                    String contours = props.getProperty("contours");
                    if (contours != null) contourOverlay = Boolean.parseBoolean(contours);
                    boolean freezeShowWaypoints = false;
                    String showWp = props.getProperty("showWaypoints");
                    if (showWp != null) {
                        showWaypoints = Boolean.parseBoolean(showWp);
                    } else {
                        // Existing world from before this field existed: take the current config
                        // value once, then freeze it in this world's state file so changing the
                        // "default for new worlds" option can never alter an existing save.
                        showWaypoints = VoxyMapConfig.SHOW_WAYPOINTS.get();
                        freezeShowWaypoints = true;
                    }
                    String scale = props.getProperty("mapScale");
                    if (scale != null) {
                        try {
                            mapScale = Math.max(1, Math.min(8, Integer.parseInt(scale.trim())));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    String savedView3d = props.getProperty("view3d");
                    if (savedView3d != null) view3d = Boolean.parseBoolean(savedView3d);
                    String sYaw = props.getProperty("view3dYaw");
                    String sPitch = props.getProperty("view3dPitch");
                    String sDist = props.getProperty("view3dDistance");
                    if (sYaw != null && sPitch != null && sDist != null) {
                        try {
                            view3dYaw = Float.parseFloat(sYaw);
                            view3dPitch = Float.parseFloat(sPitch);
                            view3dDistance = Math.max(1f, Float.parseFloat(sDist));
                            view3dCameraSaved = true;
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    String savedZoom = props.getProperty("zoom");
                    if (savedZoom != null) {
                        try {
                            zoom = Math.max(0.04, Math.min(8.0, Double.parseDouble(savedZoom.trim())));
                        } catch (NumberFormatException ignored) {
                        }
                    } else {
                        zoom = VoxyMapConfig.DEFAULT_ZOOM.get();
                    }
                    if (freezeShowWaypoints) saveUiState();
                    return;
                } catch (Throwable ignored) {
                }
            }
        }
        applyConfiguredDefaults();
        // First map use of a new world: persist the configured initial defaults, including the
        // waypoint-layer value, so later config changes stay "new world defaults" only.
        saveUiState();
    }

    private void applyConfiguredDefaults() {
        String defaultStyle = VoxyMapConfig.DEFAULT_STYLE.get();
        for (String name : MapStyles.NAMES) {
            if (name.equals(defaultStyle)) {
                style = name;
                break;
            }
        }
        biomeOverlay = VoxyMapConfig.SHOW_BIOMES.get();
        renderDistanceOverlay = VoxyMapConfig.SHOW_RENDER_DISTANCE.get();
        contourOverlay = VoxyMapConfig.DRAW_CONTOURS.get();
        showWaypoints = VoxyMapConfig.SHOW_WAYPOINTS.get();
        mapScale = VoxyMapConfig.MAP_SCALE.get();
        zoom = VoxyMapConfig.DEFAULT_ZOOM.get();
    }

    /**
     * Loads the per-world UI state of the world that is active now, on the calling (main) thread.
     * Called when the map screen opens so remember3dView/rememberZoom do not consult the previous
     * world's values before the async map build had a chance to load them.
     */
    public void loadCurrentWorldUiState() {
        if (!isMapDimension()) return;
        Level level = Minecraft.getInstance().level;
        Path storage = findStorage();
        if (storage == null) return;
        // Only mark the level as handled once its store exists. Monitors such as the in-world
        // waypoint bridge read showWaypoints before any map screen opens; retrying on later ticks
        // picks up the saved value as soon as Voxy has created/resolved the dimension storage.
        uiStateLevel = level;
        // Already loaded for this dimension (map reopened, window resized, back from the config
        // screen). Comparing the resolved path instead of "!= null" keeps the state per dimension.
        if (storage.equals(lastStorage)) return;
        lastStorage = storage;
        loadUiState();
    }

    private void saveUiState() {
        Path storage = lastStorage;
        if (storage == null) return;
        try {
            Path file = uiStateFile(storage);
            Files.createDirectories(file.getParent());
            Properties props = new Properties();
            props.setProperty("style", style);
            props.setProperty("biomes", Boolean.toString(biomeOverlay));
            props.setProperty("renderDistance", Boolean.toString(renderDistanceOverlay));
            props.setProperty("contours", Boolean.toString(contourOverlay));
            props.setProperty("showWaypoints", Boolean.toString(showWaypoints));
            props.setProperty("mapScale", Integer.toString(mapScale));
            props.setProperty("view3d", Boolean.toString(view3d));
            if (view3dCameraSaved) {
                props.setProperty("view3dYaw", Float.toString(view3dYaw));
                props.setProperty("view3dPitch", Float.toString(view3dPitch));
                props.setProperty("view3dDistance", Float.toString(view3dDistance));
            }
            try (OutputStream out = Files.newOutputStream(file)) {
                props.store(out, "voxymap per-world ui state");
            }
        } catch (Throwable ignored) {
        }
    }

    /** Compact memory breakdown for the performance panel. */
    public String perfMemoryLine() {
        LiveTileStore live = liveTiles;
        if (live == null) return "tiles=0";
        // the biome overlay lives in one NativeImage (released when the overlay is off), so report
        // its real size instead of a parsed border array
        long biomeBytes = biomeTextureId == null ? 0L
                : (long) biomeTextureWidth * biomeTextureHeight * Integer.BYTES;
        int labelBytes = biomeLabelsFlat.length * Integer.BYTES;
        int colorPx = tileColorFrame == null ? 0 : tileColorFrame.width * tileColorFrame.height;
        return "tiles=" + live.tileCount()
                + " pixels=" + (live.pixelBytesEstimate() >> 20) + "MB"
                + " rgb=" + (live.rgbBytesEstimate() >> 20) + "MB"
                + " textures=" + live.textureCount()
                + " srcIdx=" + live.sourceIndexTiles()
                + " biome=" + (biomeBytes >> 20) + "MB"
                + " labels=" + (labelBytes >> 10) + "KB"
                + " 3dColor=" + (colorPx / 1_000_000) + "Mpx";
    }

    public int tileTextureCount() {
        LiveTileStore live = liveTiles;
        return live == null ? 0 : live.textureCount();
    }

    public long tileTextureBytes() {
        LiveTileStore live = liveTiles;
        return live == null ? 0 : live.textureBytes();
    }

    public int tileDiskFiles() {
        LiveTileStore live = liveTiles;
        return live == null ? 0 : live.diskCacheFiles();
    }

    public long tileDiskBytes() {
        LiveTileStore live = liveTiles;
        return live == null ? 0 : live.diskCacheBytes();
    }

    /** Diagnostic lines for the in-game debug panel (Q when debugEnabled). */
    public List<String> debugLines() {
        List<String> out = new ArrayList<>();
        Snapshot s = snap;
        out.add("voxymap " + AboutInfo.modVersion() + "  cache v" + CACHE_VERSION);
        out.add("storage: " + (lastStorage == null ? "-" : lastStorage));
        if (isTile2DMode()) {
            LiveTileStore live = liveTiles;
            out.add("state: ready=" + isReady() + " loading=" + loading
                    + " styleChanging=" + styleChanging + " mapOpen=" + mapOpen);
            out.add("style: " + style + "  scale=1:" + mapScale + "  error: "
                    + (error.isEmpty() ? "-" : error));
            out.add("tiles: " + (live == null ? "none"
                    : live.tileCount() + " (liveOnly=" + live.liveOnlyTileCount()
                    + "), " + live.sectionCount() + " sections"));
            out.add("biome labels: " + (biomeLabelsFlat.length / 3));
            out.add(VoxyLiveProbe.statsLine());
            return out;
        }
        out.add("map: " + (s == null ? "none" : s.width + "x" + s.height)
                + "  px=" + (s == null ? "-" : String.valueOf(s.pixelBlocks))
                + "  origin=" + (s == null ? "-" : s.minWX + "," + s.minWZ));
        out.add("state: ready=" + isReady() + " loading=" + loading + " prog=" + progress + " styleChanging=" + styleChanging);
        out.add("style: " + style + "  error: " + (error.isEmpty() ? "-" : error));
        out.add("scale: 1:" + mapScale + "  (" + effectivePixelBlocks() + " blocks/px)");
        out.add("epoch=" + worldEpoch + " initDone=" + initialRefreshDone
                + " pending=" + isInitialRefreshPending() + " newWorld=" + isNewWorldNow());
        long secs = sessionStartMs == 0 ? 0 : (System.currentTimeMillis() - sessionStartMs) / 1000L;
        out.add("session: " + secs + "s  delay=" + VoxyMapConfig.INITIAL_REFRESH_DELAY_MINUTES.get() + "min");
        out.add("labels: " + (biomeLabelsFlat.length / 3) + "  biomes: " + (s == null ? 0 : s.biomeNames.size()));
        VoxyIndex idx = sectionIndex;
        out.add("refresh: " + (lastRefreshIncremental ? "incremental" : "full")
                + "  changed=" + lastChangedSections + "  took=" + lastRefreshMs + "ms"
                + "  index=" + (idx == null ? "none" : idx.count() + "@seq" + idx.dbSequence));
        long stillSec = stillSinceMs == 0 ? 0 : (System.currentTimeMillis() - stillSinceMs) / 1000L;
        out.add("auto: mode=" + VoxyMapConfig.AUTO_REFRESH_MODE.get() + " mapOpen=" + mapOpen
                + " gentle=" + (gentleActive ? gentleStage : "idle") + " needsFast=" + needsFast
                + " frontier=" + (frontierNear ? "near" : "far")
                + " age=" + String.format(java.util.Locale.ROOT, "%.1f", snapshotAgeMinutes()) + "min"
                + " still=" + stillSec + "s");
        Runtime rt = Runtime.getRuntime();
        LiveTileStore live = liveTiles;
        out.add(live == null ? "live tiles: none"
                : "live tiles: " + live.tileCount() + " (seed=" + live.seedTileCount()
                + ", liveOnly=" + live.liveOnlyTileCount() + "), " + live.sectionCount() + " sections");
        out.add(VoxyLiveProbe.statsLine());
        out.add("mem: " + (rt.totalMemory() - rt.freeMemory()) / 1048576L + " / " + rt.maxMemory() / 1048576L + " MB");
        return out;
    }

    public boolean getView3d() {
        return view3d;
    }

    public float getView3dYaw() {
        return view3dYaw;
    }

    public float getView3dPitch() {
        return view3dPitch;
    }

    public float getView3dDistance() {
        return view3dDistance;
    }

    public boolean hasView3dCamera() {
        return view3dCameraSaved;
    }

    public void setView3dCamera(float yaw, float pitch, float distance) {
        view3dYaw = yaw;
        view3dPitch = pitch;
        view3dDistance = Math.max(1f, distance);
        view3dCameraSaved = true;
        saveUiState();
    }

    public void setView3d(boolean value) {
        if (view3d == value) return;
        view3d = value;
        saveUiState();
    }

    public void setStyle(String s) {
        if (!isReady() || loading || styleChanging) {
            if (RefreshDebug.enabled()) {
                RefreshDebug.chat("style change ignored: ready=" + isReady() + " loading=" + loading
                        + " changing=" + styleChanging, net.minecraft.ChatFormatting.YELLOW);
            }
            return;
        }
        style = s;
        saveUiState();
        if (isTile2DMode()) {
            // each tile re-colours independently; no global map re-render is required
            lastRenderedStyle = s;
            LiveTileStore live = ensure2DStore();
            live.invalidateAllColors();
            styleChanging = false;
            styleChangeStartMs = 0;
            if (RefreshDebug.enabled()) {
                RefreshDebug.chat("style -> " + s + " (tiles)", net.minecraft.ChatFormatting.DARK_GRAY);
            }
            return;
        }
        Snapshot target = snap;
        int sea = seaLevel();
        styleChanging = true;
        styleChangeStartMs = System.currentTimeMillis();
        if (RefreshDebug.enabled()) {
            RefreshDebug.chat("style -> " + s + " (" + (target == null ? 0 : target.width) + "x"
                    + (target == null ? 0 : target.height) + ")", net.minecraft.ChatFormatting.DARK_GRAY);
        }
        loader.submit(() -> {
            try {
                int[] rgb = renderColor(target, s, sea, false);
                Minecraft.getInstance().execute(() -> {
                    try {
                        uploadTexture(target, rgb);
                        lastRenderedStyle = s;
                    } finally {
                        styleChanging = false;
                        styleChangeStartMs = 0;
                        if (colorRerenderQueued) {
                            colorRerenderQueued = false;
                            requestColorRerender();
                        }
                    }
                });
            } catch (Throwable t) {
                t.printStackTrace();
                styleChanging = false;
                styleChangeStartMs = 0;
                if (colorRerenderQueued) {
                    colorRerenderQueued = false;
                    requestColorRerender();
                }
            }
        });
    }

    /**
     * Re-renders the colour buffer only (no data reload). Used when a display option such as the
     * contour overlay changes; much cheaper than a full refresh.
     */
    public void requestColorRerender() {
        if (!isReady() || loading) return;
        if (styleChanging) {
            // Queue instead of dropping: the contour overlay can be toggled while the post-enter/auto-hide
            // recolour is still running, and dropping it left the 3D view showing the old colour.
            colorRerenderQueued = true;
            return;
        }
        if (isTile2DMode()) {
            LiveTileStore live = ensure2DStore();
            live.invalidateAllColors();
            return;
        }
        Snapshot target = snap;
        if (target == null) return;
        int sea = seaLevel();
        String current = style;
        styleChanging = true;
        styleChangeStartMs = System.currentTimeMillis();
        loader.submit(() -> {
            try {
                int[] rgb = renderColor(target, current, sea, false);
                Minecraft.getInstance().execute(() -> {
                    try {
                        uploadTexture(target, rgb);
                        lastRenderedStyle = current;
                    } finally {
                        styleChanging = false;
                        styleChangeStartMs = 0;
                        if (colorRerenderQueued) {
                            colorRerenderQueued = false;
                            requestColorRerender();
                        }
                    }
                });
            } catch (Throwable t) {
                t.printStackTrace();
                styleChanging = false;
                styleChangeStartMs = 0;
                if (colorRerenderQueued) {
                    colorRerenderQueued = false;
                    requestColorRerender();
                }
            }
        });
    }

    private void ensureDefaultStyle() {
        if (styleInitialized) return;
        styleInitialized = true;
        String s = VoxyMapConfig.DEFAULT_STYLE.get();
        for (String n : MapStyles.NAMES) {
            if (n.equals(s)) {
                style = n;
                return;
            }
        }
    }

    /** Called when the client leaves a world or joins another one. */
    public void resetForNewWorld() {
        sessionStartMs = 0;
        lastAutoRefreshMs = 0;
        lastUpdateX = Double.NaN;
        lastUpdateZ = Double.NaN;
        initialRefreshDone = false;
        worldEpoch++;
        // Keep the built grid and the rendered colours: rejoining the same world can re-upload the
        // cached texture instead of rebuilding and re-rendering (see updateAsync). A different world
        // is detected by comparing the storage path (needsWorldReload) and drops the old grid first.
        releaseTextures();
        dropAnalysisCaches();
        releaseLiveTiles();
        // GPU-side 3D tiles belong to the previous world as well; the screen's clear on close is
        // not a reliable world-change path (leaving the world need not close the map) (fix 7)
        clearGpu3DTiles();
        tile2dStorage = null;
        // 3D and forced-grid state is per-world too: without this a new world could inherit the
        // previous world's 3D mode/camera or its safety-grid choice, and the first saveUiState()
        // would write the current values into the previous world's state file
        view3d = false;
        view3dCameraSaved = false;
        view3dYaw = (float) Math.toRadians(45);
        view3dPitch = (float) Math.toRadians(-50);
        view3dDistance = 1500f;
        skipBiomeLabels = false;
        contourOverride = null;
        pixelBlocksOverride = 0;
        allowOversize = false;
        // do not persist per-world UI state until the new world's storage is known
        lastStorage = null;
        uiStateLevel = null;
        error = "";
        progress = -1;
        biomeKeyCache.clear();
        BiomeTintTable.INSTANCE.captureRegistry(null);
        applyConfiguredDefaults();
    }

    /**
     * Drops the caches that pin the previous world's snapshot and its per-pixel arrays. The kept
     * snapshot/colour frame are deliberately retained so rejoining the same world can re-upload the
     * texture, but the terrain analysis (~30 B/px) has no value once the world is gone and would
     * otherwise keep the old world in memory (doubling the peak when another world is built).
     */
    private void dropAnalysisCaches() {
        terrainCache = null;
        biomeEdgeVersion = 0;
        clearBiomeLabels();
    }

    /** True when the kept snapshot does not belong to the world that is loaded now. */
    public boolean needsWorldReload() {
        if (snap == null) return false;
        Path storage = findStorage();
        return storage == null || !storage.equals(snapStorage);
    }

    /**
     * Drops the kept snapshot and its textures before a different world is built. The GPU-side 3D
     * tiles belong to the old world as well, so they are cleared here too (the screen's own clear
     * is not guaranteed to run, e.g. when the world is left without closing the map screen).
     */
    public void dropSnapshotForWorldChange() {
        clearGpu3DTiles();
        if (snap == null && colorFrame == null) return;
        snap = null;
        snapStorage = null;
        sectionIndex = null;
        pendingBuiltIndex = null;
        colorFrame = null;
        lastRenderedStyle = null;
        dropAnalysisCaches();
        releaseLiveTiles();
        releaseAllTextures();
    }

    // ------------------------------------------------------------- update

    public void updateAsync() {
        updateAsync(false, RefreshTrigger.INTERNAL, "");
    }

    /**
     * @param forceReload when true the disk cache is ignored and the Voxy storage is re-read
     */
    public void updateAsync(boolean forceReload) {
        updateAsync(forceReload, RefreshTrigger.INTERNAL, "");
    }

    public void updateAsync(boolean forceReload, RefreshTrigger trigger) {
        updateAsync(forceReload, trigger, "");
    }

    /**
     * @param forceReload  when true the disk cache is ignored and the Voxy storage is re-read
     * @param trigger      what started this refresh (for the optional chat report)
     * @param fallbackNote why an incremental refresh fell back to this full rebuild ("" = none)
     */
    public void updateAsync(boolean forceReload, RefreshTrigger trigger, String fallbackNote) {
        // A dimension change can start a build before the next tick() refreshed the rules; without
        // this the first tiles of a new dimension were decoded with the previous dimension's rules
        // (the nether then kept its ceiling on part of the map).
        refreshDimensionRules();
        if (isTile2DMode()) {
            // The 2D map has no global refresh lane. A manual refresh drops the in-memory tiles;
            // they are rebuilt from the per-tile cache / Voxy storage on the next frame.
            ensure2DStore();
            if (forceReload) {
                // Voxy may have appended id_mappings after the map first opened. Reload the table
                // first; the completion callback then drops the stale tiles/caches and schedules
                // the rescan. Dropping them here would rebuild with the same stale table and leave
                // the grey FALLBACK pixels in place.
                ensureWaterIdsAsync(true, true);
            } else {
                ensureWaterIdsAsync();
            }
            return;
        }
        final long reportStart = System.nanoTime();
        final RefreshReport report = new RefreshReport(trigger, fallbackNote);
        final long jobToken = refreshToken.incrementAndGet();
        ensureDefaultStyle();
        if (requested.getAndSet(true)) return;
        loading = true;
        progress = 0;
        error = "";
        outOfMemory = false;
        oversizePixels = 0;
        oversizeLimit = 0;
        oversizeSafePixelBlocks = 0;
        Minecraft mc = Minecraft.getInstance();
        final int sea = seaLevel();
        final int epoch = worldEpoch;
        loader.submit(() -> {
            boolean handedToMainThread = false;
            Snapshot prevSnap = null;
            Path prevSnapStorage = null;
            VoxyIndex prevIndex = null;
            Snapshot built = null;
            boolean freshlyBuilt = false;
            try {
                prevSnap = snap;
                prevSnapStorage = snapStorage;
                prevIndex = sectionIndex;
                // the world changed after this request was queued: drop it instead of uploading the
                // previous world's map into the new one
                if (epoch != worldEpoch) return;
                Path storage = findStorage();
                if (storage != null) {
                    lastStorage = storage;
                    loadUiState();
                }
                if (storage == null) {
                    error = "no Voxy storage found for this world";
                    return;
                }
                // rejoining the world whose grid is still in memory: re-upload the rendered texture
                // when the palette has not changed, otherwise only re-render, never rebuild
                boolean sameWorld = snap != null && storage.equals(snapStorage);
                if (sameWorld && !forceReload) {
                    final Snapshot kept = snap;
                    ColorFrame keptFrame = colorFrame;
                    final int[] keptRgb = keptFrame == null ? null : keptFrame.rgb;
                    if (keptRgb != null && style.equals(lastRenderedStyle)) {
                        handedToMainThread = true;
                        mc.execute(() -> {
                            try {
                                uploadTexture(kept, keptRgb);
                                progress = 100;
                                Minecraft m = Minecraft.getInstance();
                                if (m.player != null) {
                                    lastUpdateX = m.player.getX();
                                    lastUpdateZ = m.player.getZ();
                                }
                            } finally {
                                loading = false;
                                requested.set(false);
                            }
                        });
                        return;
                    }
                } else if (!sameWorld) {
                    dropSnapshotForWorldChange();
                }
                built = forceReload ? null : (sameWorld ? snap : loadCache(storage));
                // a cache from a different map scale cannot be reused: rebuild at the new scale
                if (built != null && built.pixelBlocks != effectivePixelBlocks()) built = null;
                if (built == null) {
                    built = buildPixels(storage, jobToken);
                    if (built == null) {
                        // oversize warning (dialog) or a genuinely empty storage
                        if (oversizePixels > 0) return;
                        error = "no sections found in Voxy storage";
                        return;
                    }
                    if (epoch != worldEpoch) return;
                    long t = System.nanoTime();
                    saveCache(storage, built);
                    report.cacheVxmMs = (System.nanoTime() - t) / 1_000_000L;
                    freshlyBuilt = true;
                    incrementalRefreshCount = 0;
                }
                if (epoch != worldEpoch) return;
                if (built != null) {
                    VoxyIndex idx = pendingBuiltIndex;
                    pendingBuiltIndex = null;
                    if (idx == null) idx = loadSectionIndex(storage, built);
                    sectionIndex = idx;
                    if (freshlyBuilt) {
                        long t = System.nanoTime();
                        saveSectionIndex(storage, built, idx);
                        report.cacheVxiMs = (System.nanoTime() - t) / 1_000_000L;
                    }
                }
                snap = built;
                snapStorage = storage;
                if (!freshlyBuilt) {
                    // age of a cache loaded from disk (not a fresh build)
                    try {
                        lastSnapshotWallMs = Files.getLastModifiedTime(cacheFile(storage)).toMillis();
                    } catch (Exception ignored) {
                        lastSnapshotWallMs = 0;
                    }
                }
                final Snapshot target = built;
                final String renderStyle = style;
                progress = 82;
                // the rendered colour cache turns a ~5 s re-render after a restart into a file read
                int[] cachedRgb = forceReload ? null : loadColorCache(storage, target, renderStyle, sea);
                if (cachedRgb == null) {
                    renderToken = jobToken;
                    try {
                        cachedRgb = renderColor(target, renderStyle, sea);
                    } finally {
                        renderToken = 0;
                    }
                    checkJob(jobToken);
                    long t = System.nanoTime();
                    saveColorCache(storage, target, renderStyle, sea, cachedRgb);
                    report.cacheVxcMs = (System.nanoTime() - t) / 1_000_000L;
                }
                final int[] rgb = cachedRgb;
                progress = 95;
                checkJob(jobToken);
                if (freshlyBuilt) {
                    lastSnapshotWallMs = System.currentTimeMillis();
                    needsFast = false;
                }
                handedToMainThread = true;
                mc.execute(() -> {
                    try {
                        if (jobToken != refreshToken.get()) {
                            progress = -1;
                            return;
                        }
                        progress = 95;
                        uploadTexture(target, rgb);
                        lastRenderedStyle = renderStyle;
                        outOfMemory = false;
                        progress = 100;
                    } finally {
                        loading = false;
                        requested.set(false);
                    }
                });
                if (mc.player != null) {
                    lastUpdateX = mc.player.getX();
                    lastUpdateZ = mc.player.getZ();
                }
            } catch (RefreshCancelled cancelled) {
                report.cancelled = true;
                restorePreviousSnapshot(prevSnap, prevSnapStorage);
                sectionIndex = prevIndex;
            } catch (OutOfMemoryError oom) {
                oom.printStackTrace();
                // The colour pass died: put the previous snapshot back so the map/3D view never
                // shows new terrain with the old colour buffer (that is what produced the black
                // patches), then offer the safe scaling like any other too-large map.
                restorePreviousSnapshot(prevSnap, prevSnapStorage);
                sectionIndex = prevIndex;
                outOfMemory = true;
                error = "OutOfMemoryError";
                if (built != null && !allowOversize) {
                    long limit = mapPixelLimit();
                    long px = (long) built.width * built.height;
                    long blockW = (long) built.width * built.pixelBlocks;
                    long blockH = (long) built.height * built.pixelBlocks;
                    int safe = Math.max(1, built.pixelBlocks);
                    long safePx = px;
                    while (safe < 8) {
                        safePx = (blockW / safe) * (blockH / safe);
                        if (safePx <= limit) break;
                        safe++;
                    }
                    oversizePixels = px;
                    oversizeLimit = limit;
                    oversizeSafePixelBlocks = safePx <= limit ? safe : 0;
                }
            } catch (Throwable t) {
                t.printStackTrace();
                error = t.getClass().getSimpleName() + ": " + t.getMessage();
                // a failed build/render must not leave a half-updated snapshot behind either
                restorePreviousSnapshot(prevSnap, prevSnapStorage);
                sectionIndex = prevIndex;
            } finally {
                pendingBuiltIndex = null;
                if (!handedToMainThread) {
                    loading = false;
                    progress = -1;
                    requested.set(false);
                }
                report.mode = "full";
                report.totalSections = sectionIndex != null ? sectionIndex.count() : 0;
                report.error = error;
                report.totalMs = (System.nanoTime() - reportStart) / 1_000_000L;
                report.emit();
            }
        });
    }

    /** True while the initial refresh is still waiting for its delay. */
    /** Puts the snapshot that was current before a failed update back, so data and colours stay paired. */
    private void restorePreviousSnapshot(Snapshot previous, Path previousStorage) {
        snap = previous;
        snapStorage = previousStorage;
        // the partially built analysis cache must not stay paired with a different snapshot
        terrainCache = null;
    }

    // ------------------------------------------------------ incremental refresh (M2)

    /** True when an automatic refresh may use the section index instead of a full rebuild. */
    public boolean canIncrementalRefresh() {
        if (!VoxyMapConfig.INCREMENTAL_REFRESH.get()) return false;
        // periodic calibration: incremental merges cannot lower a column, so rebuild fully now and
        // then instead of letting rare Voxy upserts drift forever
        if (incrementalRefreshCount >= 20) return false;
        Snapshot s = snap;
        VoxyIndex idx = sectionIndex;
        if (s == null || idx == null || idx.stamp != s.stamp) return false;
        if (idx.pixelBlocks != effectivePixelBlocks() || idx.maxLodLevel != lodCap()) return false;
        Path storage = findStorage();
        return storage != null && storage.equals(snapStorage);
    }

    /** Result of comparing the current DB sections against the previous index. */
    private static final class IncrementalScan {
        final long[] keys;
        final long[] hashes;
        final long[] changedKeys;
        final byte[][] changedVals;
        final int removed;
        final boolean tooMany;
        final boolean boundsChanged;

        IncrementalScan(long[] keys, long[] hashes, long[] changedKeys, byte[][] changedVals,
                        int removed, boolean tooMany, boolean boundsChanged) {
            this.keys = keys;
            this.hashes = hashes;
            this.changedKeys = changedKeys;
            this.changedVals = changedVals;
            this.removed = removed;
            this.tooMany = tooMany;
            this.boundsChanged = boundsChanged;
        }
    }

    /** Thrown when a background/fast refresh is cancelled (map closed, world changed, ...). */
    private static final class RefreshCancelled extends RuntimeException {
        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    private static void gentleSleep(int ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void checkJob(long token) {
        if (token != 0 && token != refreshToken.get()) throw new RefreshCancelled();
    }

    private void gentleCheckpoint(long token, int sleepMs) {
        checkJob(token);
        if (mapOpen || requested.get()) throw new RefreshCancelled();
        gentleSleep(sleepMs);
    }

    /**
     * Background lane: incremental only, single thread, explicitly budgeted. It never touches the
     * GPU, never writes cache files and never triggers a full rebuild. When the cheap path cannot
     * produce a correct result it only marks {@link #needsFast} and stops.
     */
    private void markNeedsFast(String reason) {        needsFast = true;
        if (RefreshDebug.enabled()) {
            RefreshDebug.chat("gentle stopped: " + reason + " -> fast refresh on next open",
                    ChatFormatting.YELLOW);
        }
    }

    private void gentleRefresh(long token, boolean moving) {
        Snapshot prevSnap = snap;
        Path prevStorage = snapStorage;
        VoxyIndex prevIndex = sectionIndex;
        List<Object> handles = new ArrayList<>();
        Object db = null;
        try {
            if (prevSnap == null || prevIndex == null || mapOpen) return;
            if (!canIncrementalRefresh()) {
                markNeedsFast("index unavailable");
                return;
            }
            Path storage = findStorage();
            if (storage == null || !storage.equals(prevStorage)) {
                markNeedsFast("world changed");
                return;
            }
            loadUiState();
            final String renderStyle = style;
            final int sea = seaLevel();
            if (prevSnap.pixelBlocks != effectivePixelBlocks() || prevIndex.maxLodLevel != lodCap()) {
                markNeedsFast("map scale/LOD changed");
                return;
            }
            int sleepMs = Math.max(4, VoxyMapConfig.GENTLE_BUDGET_MS_PER_10S.get() / 5);
            if (moving) sleepMs = Math.max(8, VoxyMapConfig.GENTLE_BUDGET_MS_PER_10S.get() / 2);
            db = RocksBridge.openReadOnly(storage.toString(), handles);
            Object sections = handles.get(1);
            Object mappings = handles.get(2);
            long seq = RocksBridge.latestSequence(db);
            if (seq >= 0 && seq == prevIndex.dbSequence) {
                return; // nothing has been written since the last snapshot
            }
            gentleStage = "scan";
            IncrementalScan scan = scanIncremental(db, sections, prevIndex, token, sleepMs);
            if (scan == null) return;
            if (scan.tooMany || scan.removed > 0 || scan.boundsChanged) {
                markNeedsFast(scan.tooMany ? "too many changed sections"
                        : (scan.removed > 0 ? "sections removed" : "map bounds grew"));
                return;
            }
            if (scan.changedKeys.length == 0) {
                sectionIndex = new VoxyIndex(prevSnap.stamp, seq, prevSnap.minWX, prevSnap.minWZ,
                        prevSnap.width, prevSnap.height, prevSnap.pixelBlocks,
                        prevIndex.maxLodLevel, scan.keys, scan.hashes);
                return;
            }
            if (RefreshDebug.verbose()) {
                RefreshDebug.chat("gentle scan: changed=" + scan.changedKeys.length
                        + " / " + prevIndex.count() + " sections", ChatFormatting.DARK_GRAY);
            }
            gentleStage = "decode";
            Map<Integer, String> biomeNames = new HashMap<>(prevSnap.biomeNames);
            Set<Long> loadedWaterIds = loadWaterIds(db, mappings, biomeNames);
            final Set<Long> waterIds = loadedWaterIds == null ? Set.of() : loadedWaterIds;
            waterIdsCache = waterIds;
            int changed = scan.changedKeys.length;
            int dx0 = Integer.MAX_VALUE, dz0 = Integer.MAX_VALUE;
            int dx1 = Integer.MIN_VALUE, dz1 = Integer.MIN_VALUE;
            for (long key : scan.changedKeys) {
                int lvl = (int) ((key >>> 60) & 0xF);
                int scale = 1 << lvl;
                int sx = (int) ((key << 36) >> 40), sz = (int) ((key << 12) >> 40);
                long wx0 = (long) sx * 32 * scale, wz0 = (long) sz * 32 * scale;
                int px0 = (int) ((wx0 - prevSnap.minWX) / prevSnap.pixelBlocks);
                int px1 = (int) ((wx0 + scale - 1 - prevSnap.minWX) / prevSnap.pixelBlocks);
                int pz0 = (int) ((wz0 - prevSnap.minWZ) / prevSnap.pixelBlocks);
                int pz1 = (int) ((wz0 + scale - 1 - prevSnap.minWZ) / prevSnap.pixelBlocks);
                if (px0 < dx0) dx0 = px0;
                if (px1 > dx1) dx1 = px1;
                if (pz0 < dz0) dz0 = pz0;
                if (pz1 > dz1) dz1 = pz1;
            }
            dx0 = Math.max(0, dx0);
            dz0 = Math.max(0, dz0);
            dx1 = Math.min(prevSnap.width - 1, dx1);
            dz1 = Math.min(prevSnap.height - 1, dz1);
            long dirtyArea = (long) (dx1 - dx0 + 1) * (dz1 - dz0 + 1);
            if (dirtyArea > 2_000_000L) {
                // too much pixel work for a background lane: leave it to the fast lane on open
                markNeedsFast("dirty area too large");
                return;
            }
            long[] pixels = prevSnap.pixels.clone();
            for (int i = 0; i < changed; i++) {
                if ((i & 31) == 0) gentleCheckpoint(token, sleepMs);
                Decoded d = decodeSection(scan.changedKeys[i], scan.changedVals[i], waterIds);
                if (d != null) {
                    flushSection(d.key(), d.cols(), pixels, prevSnap.width, prevSnap.height,
                            prevSnap.minWX, prevSnap.minWZ, prevSnap.pixelBlocks);
                }
            }
            gentleCheckpoint(token, 0);
            if (mapOpen) return;
            Snapshot built = new Snapshot(pixels, prevSnap.width, prevSnap.height,
                    prevSnap.minWX, prevSnap.minWZ, prevSnap.pixelBlocks, biomeNames, System.nanoTime());
            VoxyIndex newIndex = new VoxyIndex(built.stamp, seq,
                    built.minWX, built.minWZ, built.width, built.height, built.pixelBlocks,
                    prevIndex.maxLodLevel, scan.keys, scan.hashes);
            gentleStage = "color";
            RefreshReport report = new RefreshReport(RefreshTrigger.INTERNAL, "");
            ColorPatch patch = incrementalColorPatch(built, prevSnap, terrainCache, renderStyle, sea,
                    dx0, dz0, dx1, dz1, report);
            if (patch == null) {
                // the cheap colour path declined; keep the committed snapshot/colour untouched
                markNeedsFast("colour patch declined: "
                        + (report.colorFallback.isEmpty() ? "not safe" : report.colorFallback));
                terrainCache = null;
                return;
            }
            if (mapOpen || token != refreshToken.get()) {
                // the colour patch mutated the analysis arrays; do not leave a half-updated cache
                terrainCache = null;
                return;
            }
            snap = built;
            snapStorage = storage;
            sectionIndex = newIndex;
            ColorFrame prevFrame = colorFrame;
            colorFrame = new ColorFrame(patch.rgb, built.width, built.height,
                    prevFrame == null ? 1 : prevFrame.epoch + 1);
            lastRenderedStyle = renderStyle;
            gentlePublished = true;
            lastSnapshotWallMs = System.currentTimeMillis();
            needsFast = false;
            gentleStage = "done";
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                lastUpdateX = mc.player.getX();
                lastUpdateZ = mc.player.getZ();
            }
            lastRefreshIncremental = true;
            lastChangedSections = changed;
            lastRefreshMs = 0; // the gentle lane has no meaningful wall-clock budget target
            if (RefreshDebug.verbose()) {
                RefreshDebug.chat("gentle applied: changed=" + changed + " dirty=" + dx0 + "," + dz0
                        + ".." + dx1 + "," + dz1, ChatFormatting.DARK_GRAY);
            }
            Minecraft.getInstance().execute(this::postGentleFrontierCheck);
        } catch (RefreshCancelled ignored) {
            // map opened, world changed or another refresh took over
        } catch (Throwable t) {
            t.printStackTrace();
            markNeedsFast("background refresh failed");
        } finally {
            gentleActive = false;
            gentleStage = "";
            for (Object h : handles) RocksBridge.close(h);
            RocksBridge.close(db);
        }
    }

    /**
     * Reads keys+values once and returns the changed sections plus the new full key/hash arrays.
     * Aborts early (tooMany) when more than the configured percentage of sections changed. The
     * gentle lane passes a token/sleep pair so the scan can be paused between batches.
     */
    private IncrementalScan scanIncremental(Object db, Object sections, VoxyIndex prev,
                                            long token, int sleepMs) throws Exception {
        int maxChanged = Math.max(4096, prev.count()
                * Math.max(10, Math.min(90, VoxyMapConfig.INCREMENTAL_MAX_CHANGED_PERCENT.get())) / 100);
        int capacity = Math.max(4096, prev.count() + 4096);
        long[] keys = new long[capacity];
        long[] hashes = new long[capacity];
        long[] chKeys = new long[Math.min(maxChanged, 4096)];
        byte[][] chVals = new byte[chKeys.length][];
        int n = 0, c = 0, matched = 0;
        long minWX = Long.MAX_VALUE, maxWX = Long.MIN_VALUE;
        long minWZ = Long.MAX_VALUE, maxWZ = Long.MIN_VALUE;
        boolean tooMany = false;
        int scanned = 0;
        Object it = RocksBridge.newIterator(db, sections);
        try {
            for (RocksBridge.seekToFirst(it); RocksBridge.isValid(it); RocksBridge.next(it)) {
                byte[] kb = RocksBridge.key(it);
                if (kb == null || kb.length != 8) continue;
                long key = ByteBuffer.wrap(kb).order(ByteOrder.BIG_ENDIAN).getLong();
                int lvl = (int) ((key >>> 60) & 0xF);
                if (lvl > prev.maxLodLevel) continue;
                byte[] val = RocksBridge.value(it);
                if (val == null || val.length <= 16) continue;
                if (token != 0 && (++scanned & 2047) == 0) {
                    if (sleepMs > 0) gentleCheckpoint(token, sleepMs);
                    else checkJob(token);
                }
                long h = VoxyIndex.hashValue(val);
                int pos = prev.indexOf(key);
                if (pos >= 0) matched++;
                if (pos < 0 || prev.hashes[pos] != h) {
                    if (c >= maxChanged) {
                        tooMany = true;
                        break;
                    }
                    if (c == chKeys.length) {
                        chKeys = Arrays.copyOf(chKeys, Math.min(maxChanged, chKeys.length * 2));
                        chVals = Arrays.copyOf(chVals, chKeys.length);
                    }
                    chKeys[c] = key;
                    chVals[c] = val;
                    c++;
                }
                if (n == keys.length) {
                    keys = Arrays.copyOf(keys, keys.length + keys.length / 2 + 1024);
                    hashes = Arrays.copyOf(hashes, keys.length);
                }
                keys[n] = key;
                hashes[n] = h;
                n++;
                int scale = 1 << lvl;
                int sx = (int) ((key << 36) >> 40), sz = (int) ((key << 12) >> 40);
                long x0 = (long) sx * 32 * scale, z0 = (long) sz * 32 * scale;
                if (x0 < minWX) minWX = x0;
                if (x0 + 32L * scale > maxWX) maxWX = x0 + 32L * scale;
                if (z0 < minWZ) minWZ = z0;
                if (z0 + 32L * scale > maxWZ) maxWZ = z0 + 32L * scale;
            }
        } finally {
            RocksBridge.close(it);
        }
        boolean boundsChanged = !tooMany && (minWX < prev.minWX || minWZ < prev.minWZ
                || maxWX > prev.minWX + (long) prev.width * prev.pixelBlocks
                || maxWZ > prev.minWZ + (long) prev.height * prev.pixelBlocks);
        int removed = prev.count() - matched;
        return new IncrementalScan(Arrays.copyOf(keys, n), Arrays.copyOf(hashes, n),
                Arrays.copyOf(chKeys, c), Arrays.copyOf(chVals, c), removed, tooMany, boundsChanged);
    }

    private void finishIncrementalNoChange(Snapshot s) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            try {
                ColorFrame f = colorFrame;
                if (f != null && f.width == s.width && f.height == s.height) {
                    uploadTexture(s, f.rgb);
                }
                progress = 100;
            } finally {
                loading = false;
                requested.set(false);
            }
        });
    }

    /**
     * Incremental refresh: skip when the DB sequence did not change, otherwise hash the section
     * values, decode only changed sections, merge them into a copy of the snapshot and re-render.
     * Falls back to the normal full rebuild whenever a correct fast path cannot be guaranteed.
     */
    public void refreshIncrementalAsync() {
        refreshIncrementalAsync(RefreshTrigger.INTERNAL);
    }

    public void refreshIncrementalAsync(RefreshTrigger trigger) {
        refreshDimensionRules();
        if (!canIncrementalRefresh()) {
            updateAsync(true, trigger);
            return;
        }
        if (requested.getAndSet(true)) return;
        loading = true;
        progress = 0;
        error = "";
        outOfMemory = false;
        oversizePixels = 0;
        oversizeLimit = 0;
        oversizeSafePixelBlocks = 0;
        final long reportStart = System.nanoTime();
        final RefreshReport report = new RefreshReport(trigger, "");
        final long jobToken = refreshToken.incrementAndGet();
        final int epoch = worldEpoch;
        final int sea = seaLevel();
        final long startedNs = System.nanoTime();
        loader.submit(() -> {
            boolean handed = false;
            boolean fallback = false;
            Snapshot prevSnap = snap;
            Path prevStorage = snapStorage;
            VoxyIndex prevIndex = sectionIndex;
            try {
                if (epoch != worldEpoch) return;
                Path storage = findStorage();
                if (storage == null) {
                    error = "no Voxy storage found for this world";
                    return;
                }
                lastStorage = storage;
                loadUiState();
                // the per-world UI state may have changed the map scale; capture the style after it
                final String renderStyle = style;
                if (prevSnap == null || prevIndex == null || !storage.equals(prevStorage)
                        || prevIndex.stamp != prevSnap.stamp
                        || prevIndex.pixelBlocks != prevSnap.pixelBlocks
                        || prevSnap.pixelBlocks != effectivePixelBlocks()
                        || prevIndex.maxLodLevel != lodCap()) {
                    fallback = true;
                    report.fallbackNote = "index or geometry changed";
                    return;
                }
                long stageStart = System.nanoTime();
                List<Object> handles = new ArrayList<>();
                Object db = null;
                try {
                    db = RocksBridge.openReadOnly(storage.toString(), handles);
                    Object sections = handles.get(1);
                    Object mappings = handles.get(2);
                    long seq = RocksBridge.latestSequence(db);
                    progress = 3;
                    report.totalSections = prevIndex.count();
                    if (seq >= 0 && seq == prevIndex.dbSequence) {
                        // no write at all since the snapshot: nothing to scan or render
                        report.noChange = true;
                        report.scanMs = (System.nanoTime() - stageStart) / 1_000_000L;
                        lastRefreshIncremental = true;
                        lastChangedSections = 0;
                        lastRefreshMs = 0;
                        handed = true;
                        finishIncrementalNoChange(prevSnap);
                        return;
                    }
                    progress = 5;
                    stageStart = System.nanoTime();
                    IncrementalScan scan = scanIncremental(db, sections, prevIndex, jobToken, 0);
                    report.scanMs = (System.nanoTime() - stageStart) / 1_000_000L;
                    report.totalSections = prevIndex.count();
                    report.changed = scan.changedKeys.length;
                    report.removed = scan.removed;
                    if (scan.tooMany) {
                        fallback = true;
                        report.fallbackNote = "too many changed sections";
                        return;
                    }
                    if (scan.removed > 0) {
                        fallback = true;
                        report.fallbackNote = scan.removed + " section(s) removed";
                        return;
                    }
                    if (scan.boundsChanged) {
                        fallback = true;
                        report.fallbackNote = "map bounds grew";
                        return;
                    }
                    if (scan.changedKeys.length == 0) {
                        // unrelated column-family writes advanced the sequence but no section changed
                        VoxyIndex refreshed = new VoxyIndex(prevSnap.stamp, seq, prevSnap.minWX, prevSnap.minWZ,
                                prevSnap.width, prevSnap.height, prevSnap.pixelBlocks,
                                prevIndex.maxLodLevel, scan.keys, scan.hashes);
                        sectionIndex = refreshed;
                        saveSectionIndex(storage, prevSnap, refreshed);
                        report.noChange = true;
                        lastRefreshIncremental = true;
                        lastChangedSections = 0;
                        lastRefreshMs = 0;
                        handed = true;
                        finishIncrementalNoChange(prevSnap);
                        return;
                    }
                    progress = 30;
                    Map<Integer, String> biomeNames = new HashMap<>(prevSnap.biomeNames);
                    Set<Long> loadedWaterIds = loadWaterIds(db, mappings, biomeNames);
                    final Set<Long> waterIds = loadedWaterIds == null ? Set.of() : loadedWaterIds;
                    waterIdsCache = waterIds;
                    int changed = scan.changedKeys.length;
                    // union of the changed sections' pixel footprints (used by the colour patch)
                    int dx0 = Integer.MAX_VALUE, dz0 = Integer.MAX_VALUE;
                    int dx1 = Integer.MIN_VALUE, dz1 = Integer.MIN_VALUE;
                    for (long key : scan.changedKeys) {
                        int lvl = (int) ((key >>> 60) & 0xF);
                        int scale = 1 << lvl;
                        int sx = (int) ((key << 36) >> 40), sz = (int) ((key << 12) >> 40);
                        long wx0 = (long) sx * 32 * scale, wz0 = (long) sz * 32 * scale;
                        int px0 = (int) ((wx0 - prevSnap.minWX) / prevSnap.pixelBlocks);
                        int px1 = (int) ((wx0 + scale - 1 - prevSnap.minWX) / prevSnap.pixelBlocks);
                        int pz0 = (int) ((wz0 - prevSnap.minWZ) / prevSnap.pixelBlocks);
                        int pz1 = (int) ((wz0 + scale - 1 - prevSnap.minWZ) / prevSnap.pixelBlocks);
                        if (px0 < dx0) dx0 = px0;
                        if (px1 > dx1) dx1 = px1;
                        if (pz0 < dz0) dz0 = pz0;
                        if (pz1 > dz1) dz1 = pz1;
                    }
                    dx0 = Math.max(0, dx0);
                    dz0 = Math.max(0, dz0);
                    dx1 = Math.min(prevSnap.width - 1, dx1);
                    dz1 = Math.min(prevSnap.height - 1, dz1);
                    report.dirtyW = dx1 >= dx0 ? dx1 - dx0 + 1 : 0;
                    report.dirtyH = dz1 >= dz0 ? dz1 - dz0 + 1 : 0;
                    long mergeStart = System.nanoTime();
                    checkJob(jobToken);
                    long[] pixels = prevSnap.pixels.clone();
                    List<Future<Decoded>> futures = new ArrayList<>(BATCH);
                    for (int i = 0; i < changed; i++) {
                        final long key = scan.changedKeys[i];
                        final byte[] val = scan.changedVals[i];
                        futures.add(pool.submit(() -> decodeSection(key, val, waterIds)));
                        if (futures.size() >= BATCH) {
                            flush(futures, pixels, prevSnap.width, prevSnap.height,
                                    prevSnap.minWX, prevSnap.minWZ, prevSnap.pixelBlocks);
                            futures.clear();
                            checkJob(jobToken);
                            progress = 30 + (int) ((long) i * 35 / Math.max(1, changed));
                        }
                    }
                    flush(futures, pixels, prevSnap.width, prevSnap.height,
                            prevSnap.minWX, prevSnap.minWZ, prevSnap.pixelBlocks);
                    report.mergeMs = (System.nanoTime() - mergeStart) / 1_000_000L;
                    if (epoch != worldEpoch) return;
                    checkJob(jobToken);
                    Snapshot built = new Snapshot(pixels, prevSnap.width, prevSnap.height,
                            prevSnap.minWX, prevSnap.minWZ, prevSnap.pixelBlocks, biomeNames,
                            System.nanoTime());
                    VoxyIndex newIndex = new VoxyIndex(built.stamp, seq, built.minWX, built.minWZ,
                            built.width, built.height, built.pixelBlocks, prevIndex.maxLodLevel,
                            scan.keys, scan.hashes);
                    snap = built;
                    snapStorage = storage;
                    sectionIndex = newIndex;
                    progress = 70;
                    // fast path: only the changed part of the analysis/colours
                    long colorStart = System.nanoTime();
                    ColorPatch patch = incrementalColorPatch(built, prevSnap, terrainCache, renderStyle, sea,
                            dx0, dz0, dx1, dz1, report);
                    int[] rgb;
                    if (patch != null) {
                        report.colorMode = "patch";
                        report.contourDiff = patch.contourDiff;
                        checkJob(jobToken);
                        ColorFrame prevFrame = colorFrame;
                        colorFrame = new ColorFrame(patch.rgb, built.width, built.height,
                                prevFrame == null ? 1 : prevFrame.epoch + 1);
                        lastRenderedStyle = renderStyle;
                        rgb = patch.rgb;
                        progress = 95;
                        long t = System.nanoTime();
                        saveCache(storage, built);
                        report.cacheVxmMs = (System.nanoTime() - t) / 1_000_000L;
                        t = System.nanoTime();
                        saveColorCache(storage, built, renderStyle, sea, rgb);
                        report.cacheVxcMs = (System.nanoTime() - t) / 1_000_000L;
                        t = System.nanoTime();
                        saveSectionIndex(storage, built, newIndex);
                        report.cacheVxiMs = (System.nanoTime() - t) / 1_000_000L;
                        handed = true;
                        Minecraft.getInstance().execute(() -> {
                            try {
                                if (jobToken != refreshToken.get()) {
                                    progress = -1;
                                    return;
                                }
                                outOfMemory = false;
                                progress = 100;
                            } finally {
                                loading = false;
                                requested.set(false);
                            }
                        });
                    } else {
                        report.colorMode = "full";
                        renderToken = jobToken;
                        try {
                            rgb = renderColor(built, renderStyle, sea);
                        } finally {
                            renderToken = 0;
                        }
                        checkJob(jobToken);
                        progress = 95;
                        long t = System.nanoTime();
                        saveCache(storage, built);
                        report.cacheVxmMs = (System.nanoTime() - t) / 1_000_000L;
                        t = System.nanoTime();
                        saveColorCache(storage, built, renderStyle, sea, rgb);
                        report.cacheVxcMs = (System.nanoTime() - t) / 1_000_000L;
                        t = System.nanoTime();
                        saveSectionIndex(storage, built, newIndex);
                        report.cacheVxiMs = (System.nanoTime() - t) / 1_000_000L;
                        handed = true;
                        Minecraft.getInstance().execute(() -> {
                            try {
                                if (jobToken != refreshToken.get()) {
                                    progress = -1;
                                    return;
                                }
                                uploadTexture(built, rgb);
                                lastRenderedStyle = renderStyle;
                                outOfMemory = false;
                                progress = 100;
                            } finally {
                                loading = false;
                                requested.set(false);
                            }
                        });
                    }
                    report.colorMs = (System.nanoTime() - colorStart) / 1_000_000L;
                    lastSnapshotWallMs = System.currentTimeMillis();
                    Minecraft mc = Minecraft.getInstance();
                    if (mc.player != null) {
                        lastUpdateX = mc.player.getX();
                        lastUpdateZ = mc.player.getZ();
                    }
                    lastRefreshIncremental = true;
                    lastChangedSections = changed;
                    lastRefreshMs = (System.nanoTime() - startedNs) / 1_000_000L;
                    incrementalRefreshCount++;
                } finally {
                    for (Object h : handles) RocksBridge.close(h);
                    RocksBridge.close(db);
                }
            } catch (RefreshCancelled cancelled) {
                report.cancelled = true;
                restorePreviousSnapshot(prevSnap, prevStorage);
                sectionIndex = prevIndex;
            } catch (OutOfMemoryError oom) {
                oom.printStackTrace();
                restorePreviousSnapshot(prevSnap, prevStorage);
                sectionIndex = prevIndex;
                outOfMemory = true;
                error = "OutOfMemoryError";
            } catch (Throwable t) {
                t.printStackTrace();
                restorePreviousSnapshot(prevSnap, prevStorage);
                sectionIndex = prevIndex;
                error = t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                if (!handed) {
                    loading = false;
                    requested.set(false);
                    progress = -1;
                    lastRefreshIncremental = false;
                }
                report.mode = "incremental";
                report.fullFallback = fallback;
                report.totalMs = (System.nanoTime() - reportStart) / 1_000_000L;
                report.error = error;
                report.emit();
                if (fallback && epoch == worldEpoch) {
                    // only continue into the fast full rebuild while the map is still open
                    if (mapOpen) {
                        updateAsync(true, trigger, report.fallbackNote);
                    } else {
                        needsFast = true;
                    }
                }
            }
        });
    }

    /**
     * Pixel budget for the terrain analysis. The arrays peak at roughly 60 bytes per pixel on top of
     * the snapshot and the colour buffer, so even a large heap can only take a fraction of the
     * configured limit; when the estimate exceeds this the oversize dialog suggests a coarser scale.
     */
    private static long mapPixelLimit() {
        long configured = Math.max(10_000_000L, VoxyMapConfig.MAX_MAP_PIXELS.get());
        long heapCap = Math.max(10_000_000L, (long) (Runtime.getRuntime().maxMemory() * 0.6) / 64L);
        return Math.min(configured, heapCap);
    }

    /** Clamped LOD cap used by both the full build and the section index. */
    private static int lodCap() {
        return Math.max(0, Math.min(4, VoxyMapConfig.MAX_LOD_LEVEL.get()));
    }

    /** Reload with the suggested safe grid (coarser blocks per pixel). */
    public void retryWithSafeGrid() {
        if (oversizeSafePixelBlocks <= 0) return;
        pixelBlocksOverride = Math.max(1, oversizeSafePixelBlocks);
        allowOversize = false;
        oversizePixels = 0;
        // drop the previous (oversized) snapshot first: keeping it alive while the coarser grid is
        // being built doubles the peak, which is exactly what the safe mode is trying to avoid
        dropSnapshotForWorldChange();
        updateAsync(true, RefreshTrigger.RETRY_SAFE);
    }

    /** Reload anyway, accepting the risk of running out of memory. */
    public void retryOversized() {
        pixelBlocksOverride = 0;
        allowOversize = true;
        oversizePixels = 0;
        dropSnapshotForWorldChange();
        updateAsync(true, RefreshTrigger.RETRY_FORCE);
    }

    public boolean isInitialRefreshPending() {
        return !initialRefreshDone && VoxyMapConfig.INITIAL_REFRESH_DELAY_MINUTES.get() > 0;
    }

    /** True when this is a freshly created single-player world that is still inside the delay. */
    public boolean isNewWorldNow() {
        if (Minecraft.getInstance().getSingleplayerServer() == null) return false;
        int delayMin = VoxyMapConfig.INITIAL_REFRESH_DELAY_MINUTES.get();
        return delayMin > 0 && !isOldWorld(delayMin);
    }

    /** Skip the remaining initial delay (the player chose to refresh now). */
    public void skipInitialDelay() {
        initialRefreshDone = true;
    }

    /** True when the save already existed before this session (so SeedGen had time already). */
    private static long lastOldWorldCheck;
    private static boolean lastOldWorldResult;

    private static boolean isOldWorld(int delayMin) {
        long now = System.currentTimeMillis();
        if (now - lastOldWorldCheck < 5000) return lastOldWorldResult;
        boolean result = computeOldWorld(delayMin);
        lastOldWorldCheck = now;
        lastOldWorldResult = result;
        return result;
    }

    private static boolean computeOldWorld(int delayMin) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getSingleplayerServer() == null) return false;
        try {
            Path root = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT);
            // an existing map cache means voxymap already rendered this world before
            Path voxy = root.resolve("voxy");
            if (Files.isDirectory(voxy)) {
                try (var stream = Files.list(voxy)) {
                    for (Path p : (Iterable<Path>) stream::iterator) {
                        Path storage = p.resolve("storage");
                        if (Files.isDirectory(storage) && Files.isRegularFile(cacheFile(storage))) return true;
                    }
                }
            }
            // fall back to the save directory creation time when it is valid
            long created = 0;
            try {
                created = Files.readAttributes(root, java.nio.file.attribute.BasicFileAttributes.class)
                        .creationTime().toMillis();
            } catch (Exception ignored) {
            }
            long now = System.currentTimeMillis();
            if (created > 0 && created <= now) {
                return now - created > delayMin * 60_000L;
            }
        } catch (Exception ignored) {
        }
        // unknown world age: treat it as new so the dialog is shown instead of refreshing immediately
        return false;
    }

    /** True while the player is in the overworld (the only dimension with a supported storage). */
    private boolean overworldActive = true;

    /**
     * Called when the map screen opens. Fast lane: the cached frame is shown immediately, then the
     * fastest available refresh (incremental or full) starts. This is the only place where opening
     * the map starts a refresh.
     */
    public void onMapOpened() {
        mapOpen = true;
        mapClosedAtMs = 0;
        cancelActiveRefresh();
        if (isTile2DMode()) {
            // the unified 2D path never waits for a global snapshot/colour build
            ensure2DStore();
            // Reload mappings first; the completion callback refreshes the recorded dirty tiles
            // through the source path, so no live section is decoded with a stale table.
            ensureWaterIdsAsync(true, false);
            if (waterIdsLoaded) processPendingDirtyTiles();
            return;
        }
        if (needsWorldReload()) dropSnapshotForWorldChange();
        if (gentlePublished) {
            gentlePublished = false;
        }
        // a fresh world still inside its SeedGen delay waits for the dialog / delay
        if (isInitialRefreshPending() && isNewWorldNow()) return;
        if (snap == null) {
            if (loading) {
                openRefreshPending = true;
                return;
            }
            // first open in this session: reuse the disk cache when possible (only a full read when
            // there is no cache yet); this must not ignore .vxm/.vxc, even when auto refresh is off
            updateAsync(false, RefreshTrigger.OPEN_MAP);
            return;
        }
        if (!VoxyMapConfig.AUTO_REFRESH.get()) return;
        String mode = VoxyMapConfig.AUTO_REFRESH_MODE.get();
        if ("off".equalsIgnoreCase(mode)) return;
        if (loading) {
            openRefreshPending = true;
            return;
        }
        // fastest available: the incremental path itself falls back to a full rebuild when needed
        if (needsFast || !canIncrementalRefresh()) {
            updateAsync(true, RefreshTrigger.OPEN_MAP);
        } else {
            // do not refresh on every open: cheaply compare the DB sequence with the index; only
            // start the fast lane when the background/previous refresh is actually behind
            startOpenProbe(hasUnexploredNear());
        }
    }

    private double snapshotAgeMinutes() {
        if (lastSnapshotWallMs == 0) return Double.POSITIVE_INFINITY;
        return (System.currentTimeMillis() - lastSnapshotWallMs) / 60_000.0;
    }

    /**
     * Cheap frontier test: does the player have unexplored map cells within
     * {@code frontierDistanceChunks}? Cells are 32x32 blocks and are sampled with 3x3 pixels;
     * a cell counts as unknown when fewer than 5/9 samples contain terrain. Cells outside the
     * snapshot rectangle are unexplored by definition.
     */
    private boolean hasUnexploredNear() {
        Snapshot s = snap;
        Minecraft mc = Minecraft.getInstance();
        if (s == null || mc.player == null) return false;
        final int cellBlocks = 32;
        int cellPx = Math.max(1, cellBlocks / s.pixelBlocks);
        int radiusCells = Math.max(1,
                (VoxyMapConfig.FRONTIER_DISTANCE_CHUNKS.get() * 16 + cellBlocks - 1) / cellBlocks);
        int w = s.width, h = s.height;
        long px = Math.floorDiv((long) mc.player.getX() - s.minWX, s.pixelBlocks);
        long pz = Math.floorDiv((long) mc.player.getZ() - s.minWZ, s.pixelBlocks);
        int ccx = (int) Math.floorDiv(px, cellPx);
        int ccz = (int) Math.floorDiv(pz, cellPx);
        int rr = radiusCells * radiusCells;
        for (int dz = -radiusCells; dz <= radiusCells; dz++) {
            for (int dx = -radiusCells; dx <= radiusCells; dx++) {
                if (dx * dx + dz * dz > rr) continue;
                int cx = ccx + dx, cz = ccz + dz;
                long x0 = (long) cx * cellPx, z0 = (long) cz * cellPx;
                if (cx < 0 || cz < 0 || x0 >= w || z0 >= h) return true; // outside map = unexplored
                int valid = 0, total = 0;
                for (int sy = 0; sy < 3; sy++) {
                    int zz = (int) z0 + (cellPx <= 1 ? 0 : sy * (cellPx - 1) / 2);
                    if (zz < 0 || zz >= h) continue;
                    for (int sx = 0; sx < 3; sx++) {
                        int xx = (int) x0 + (cellPx <= 1 ? 0 : sx * (cellPx - 1) / 2);
                        if (xx < 0 || xx >= w) continue;
                        total++;
                        if (rawTop(s.pixels[zz * w + xx]) != Integer.MIN_VALUE) valid++;
                    }
                }
                if (total == 0 || valid * 9 <= total * 4) return true; // <=4/9 known -> unknown
            }
        }
        return false;
    }

    /** Opens RocksDB read-only just long enough to read the latest sequence number. */
    private static long readLatestSequence(Path storage) {
        if (storage == null || !RocksBridge.available()) return -1L;
        List<Object> handles = new ArrayList<>();
        Object db = null;
        try {
            db = RocksBridge.openReadOnly(storage.toString(), handles);
            return RocksBridge.latestSequence(db);
        } catch (Throwable t) {
            return -1L;
        } finally {
            for (Object h : handles) RocksBridge.close(h);
            RocksBridge.close(db);
        }
    }

    /**
     * Cheap freshness check on map open: if the RocksDB sequence already matches the committed
     * section index, the background/previous refresh has caught up and opening must not start any
     * work. Only a genuinely stale map enters the fast lane.
     */
    private void startOpenProbe(boolean frontierAtOpen) {
        if (!openProbeActive.compareAndSet(false, true)) return;
        final int epoch = worldEpoch;
        final long token = refreshToken.get();
        final Snapshot s = snap;
        final VoxyIndex idx = sectionIndex;
        final Path storage = snapStorage;
        loader.submit(() -> {
            try {
                if (!mapOpen || loading || requested.get() || epoch != worldEpoch
                        || token != refreshToken.get() || s != snap || idx != sectionIndex) return;
                long seq = readLatestSequence(storage);
                if (!mapOpen || loading || requested.get() || epoch != worldEpoch
                        || token != refreshToken.get()) return;
                if (seq >= 0 && idx != null && seq == idx.dbSequence) {
                    if (RefreshDebug.verbose()) {
                        RefreshDebug.chat("open probe: snapshot already fresh (seq=" + seq + ")",
                                ChatFormatting.DARK_GRAY);
                    }
                    return;
                }
                boolean frontier = frontierAtOpen || hasUnexploredNear();
                double age = snapshotAgeMinutes();
                if (!frontier && age < VoxyMapConfig.OPEN_TIME_FALLBACK_MINUTES.get()) {
                    if (RefreshDebug.verbose()) {
                        RefreshDebug.chat("open probe: frontier far, age=" + String.format(java.util.Locale.ROOT, "%.1f", age)
                                + "min < fallback", ChatFormatting.DARK_GRAY);
                    }
                    return;
                }
                if (RefreshDebug.verbose()) {
                    RefreshDebug.chat("open probe: refresh (" + (frontier ? "frontier near" : "time fallback")
                            + ", age=" + String.format(java.util.Locale.ROOT, "%.1f", age) + "min)",
                            ChatFormatting.DARK_GRAY);
                }
                if (canIncrementalRefresh()) refreshIncrementalAsync(RefreshTrigger.OPEN_MAP);
                else updateAsync(true, RefreshTrigger.OPEN_MAP);
            } finally {
                openProbeActive.set(false);
            }
        });
    }

    /** Called when the map screen is replaced/closed: the fast lane must not keep working. */
    public void onMapClosed() {
        mapOpen = false;
        mapClosedAtMs = System.currentTimeMillis();
        openRefreshPending = false;
        cancelActiveRefresh();
        // label arrays are derived from the tiles and are cheap to rebuild: do not keep them (M2)
        clearBiomeLabels();
        LiveTileStore store = liveTiles;
        if (store != null) {
            // Keep memory resident for instant reopen, but persist the dirty tiles so moving away
            // and back (or restarting the game) can use the .vxt cache instead of Voxy storage.
            store.clearViewportHint();
            store.persistDirtyTiles();
            store.persistMetadata();
        }
        // Keep the tile set and its colours alive: reopening the map should not re-decode the
        // same area or throw away the user's already-loaded view. Memory is bounded by the normal
        // evictFar pass while the map is open.
    }

    public boolean isMapOpen() {
        return mapOpen;
    }

    private void maybeRunPendingOpenRefresh() {
        if (openRefreshPending && mapOpen && !loading) {
            openRefreshPending = false;
            onMapOpened();
        }
    }

    private void cancelActiveRefresh() {
        refreshToken.incrementAndGet();
        renderToken = 0;
        gentleActive = false;
        gentleStage = "";
    }

    private static final String FAST = "fast";
    private static final String GENTLE = "gentle";

    /** Called once per client tick. */
    public void tick() {
        refreshDimensionRules();
        // the track recorder runs on every client tick regardless of the map being open: the path
        // is supposed to cover the time the player spends *outside* the map screen
        TrackOverlay.tick();
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            if (overworldActive) {
                resetForNewWorld();
                overworldActive = false;
            }
            return;
        }
        if (!isMapDimension()) {
            // A modded dimension: the map only covers the vanilla three. The save has not changed,
            // so drop just the previous dimension's tiles/state instead of a full world reset.
            if (overworldActive) {
                overworldActive = false;
                dropPerDimensionState();
            }
            return;
        }
        overworldActive = true;
        // Load the saved per-world UI state even before the map screen is opened: the in-world
        // waypoint bridge needs showWaypoints, and end-of-tick is early enough for world rendering.
        if (uiStateLevel != mc.level) loadCurrentWorldUiState();
        // the "blocks" style resolves biome colours from the world's biome registry; 26.2 keeps it
        // per-world, so cache it here (client thread) before the tint tables are rebuilt on a worker
        try {
            BiomeTintTable.INSTANCE.captureRegistry(mc.level == null ? null : mc.level.registryAccess());
        } catch (Throwable ignored) {
        }
        long nowMs = System.currentTimeMillis();
        if (sessionStartMs == 0) sessionStartMs = nowMs;
        int delayMinutes = VoxyMapConfig.INITIAL_REFRESH_DELAY_MINUTES.get();
        if (!initialRefreshDone) {
            if (delayMinutes <= 0 || nowMs - sessionStartMs > delayMinutes * 60_000L) {
                // the SeedGen delay is over; MapScreen.tick will start the first fast build if open
                initialRefreshDone = true;
            }
        }
        updatePlayerStillness(mc);
        if (styleChanging && styleChangeStartMs != 0
                && nowMs - styleChangeStartMs > 30_000L) {
            // never leave the style button disabled forever if a colour job was lost
            styleChanging = false;
            styleChangeStartMs = 0;
            if (RefreshDebug.enabled()) {
                RefreshDebug.chat("style change watchdog: forced idle", net.minecraft.ChatFormatting.YELLOW);
            }
        }
        if (isTile2DMode()) {
            teleportRefreshPending = false;
            if (!mapOpen) return; // no background tile work while the map is closed
            loadCurrentWorldUiState();
            ensureWaterIdsAsync();
            LiveTileStore store = ensure2DStore();
            long now = System.currentTimeMillis();
            // A live-key dedupe overflow or an explicit request asks for one full index rebuild.
            if (store.consumeSourceRescanRequest()
                    && (tileResyncAtMs == 0L || tileResyncAtMs > now + 1_000L)) {
                tileResyncAtMs = now + 1_000L;
            }
            if (tileResyncAtMs > 0 && now >= tileResyncAtMs) {
                // Full index rebuild (RocksDB key scan). This is deliberately rare now: live
                // sections feed the index incrementally (VoxyTileSource.addLiveKey), so routine
                // freshness only needs the cheap snapshot reopen below. A full scan still runs at
                // open when the on-disk index is stale and as a 2-minute safety net.
                // The scan itself runs in the background on its own RocksDB handle; tiles are only
                // re-queried after it swapped the new index in (see consumeIndexSwapped below).
                tileResyncAtMs = 0;
                lastTileRescanMs = now;
                MapPerf.INSTANCE.resyncs.increment();
                store.invalidateSourceIndex();
                tileResyncAtMs = now + 120_000L;
            } else if (tileRescanNeeded && now >= tileReopenAtMs) {
                // Cheap snapshot refresh while Voxy is writing: reopen the read-only handle so new
                // sections are readable, then re-query only the tiles whose section-key set changed
                // (plus negative-cache misses). This replaced the old "rebuild everything every
                // 3 seconds" loop that cancelled in-flight work and repainted the same tiles.
                tileRescanNeeded = false;
                tileReopenAtMs = now + 15_000L;
                lastTileRescanMs = now;
                MapPerf.INSTANCE.resyncs.increment();
                store.reopenSourceDb();
                store.markAllSourceStale(false);
            } else if (now - lastLiveSectionMs >= 30_000L && now >= tileReopenAtMs) {
                // No live stream: occasional refresh picks up sections written behind our back.
                tileReopenAtMs = now + 30_000L;
                store.reopenSourceDb();
                store.markAllSourceStale(false);
            }
            // A background index rebuild finished: re-query only tiles whose section-key set
            // actually changed. Closed-map writes are covered by processPendingDirtyTiles()
            // (explicit forceSourceReplace), so forcing every resident tile here duplicated work:
            // a warm open re-decoded all ~576 tiles even when their cached pixels were current.
            if (store.consumeIndexSwapped()) {
                store.markAllSourceStale(false);
            }
            maybeRecolorForTileRamp(store, now);
            maybeRefreshTileBiome(store, now);
            // Do not compete with Voxy/SeedGen for the disk while it is streaming: defer .vxt writes
            // to a quiet moment (map close/game exit always persists everything anyway).
            if (now - lastLiveSectionMs > 3_000L && now - lastTileCacheSaveMs >= 5_000L) {
                lastTileCacheSaveMs = now;
                store.persistDirtyTiles(64);
            }
            return;
        }
        if (!VoxyMapConfig.AUTO_REFRESH.get()) return;
        if (mapOpen) {
            if (teleportRefreshPending && !loading && !styleChanging) {
                teleportRefreshPending = false;
                // a map that is already open will not run the open-map probe again; refresh after
                // a teleport so far-away live tiles cannot stay on their old coarse LOD data
                updateAsync(true, RefreshTrigger.OPEN_AFTER_TRAVEL);
            }
            maybeRunPendingOpenRefresh();
            return; // fast lane is driven by the screen itself
        }
        if (!GENTLE.equalsIgnoreCase(VoxyMapConfig.AUTO_REFRESH_MODE.get())) return;
        long now = System.currentTimeMillis();
        if (now - lastFrontierProbeMs >= 1000L) {
            lastFrontierProbeMs = now;
            frontierNear = hasUnexploredNear();
            if (!frontierNear) {
                frontierStall = 0;
                frontierBackoffUntil = 0;
            }
        }
        maybeStartGentle(mc);
    }

    private void updatePlayerStillness(Minecraft mc) {
        if (mc.player == null) return;
        double x = mc.player.getX(), z = mc.player.getZ();
        long now = System.currentTimeMillis();
        if (Double.isNaN(lastPlayerX)) {
            lastPlayerX = x;
            lastPlayerZ = z;
            stillSinceMs = now;
            return;
        }
        double moved = Math.hypot(x - lastPlayerX, z - lastPlayerZ);
        if (moved > 128.0) {
            // teleport: wait for Voxy to settle before the background lane may run
            teleportUntilMs = now + 3000L;
            stillSinceMs = now;
            teleportRefreshPending = true;
        } else if (moved > 0.02) {
            stillSinceMs = now;
        }
        lastPlayerX = x;
        lastPlayerZ = z;
    }

    private void maybeStartGentle(Minecraft mc) {
        if (gentleActive || loading || needsFast) return;
        if (oversizePixels > 0 || outOfMemory) return;
        long now = System.currentTimeMillis();
        if (now < teleportUntilMs || now < frontierBackoffUntil) return;
        int idleSeconds = Math.max(1, VoxyMapConfig.GENTLE_IDLE_SECONDS.get());
        boolean still = stillSinceMs != 0 && now - stillSinceMs >= idleSeconds * 1000L;
        boolean near = frontierNear;
        boolean timeFallback = false;
        if (!near) {
            // time fallback only while standing still; it is not worth any risk of a hitch
            if (!still) return;
            if (snapshotAgeMinutes() < VoxyMapConfig.IDLE_TIME_FALLBACK_MINUTES.get()) return;
            timeFallback = true;
        }
        long cooldownMs = Math.max(3, VoxyMapConfig.FRONTIER_COOLDOWN_SECONDS.get()) * 1000L;
        if (now - lastGentleStartMs < cooldownMs) return;
        Runtime rt = Runtime.getRuntime();
        if (rt.totalMemory() > 0 && (rt.totalMemory() - rt.freeMemory()) * 100L / rt.maxMemory() > 85L) return;
        Snapshot s = snap;
        if (s == null) return;
        if (!canIncrementalRefresh()) {
            markNeedsFast("index unavailable");
            return;
        }
        gentleActive = true;
        lastGentleStartMs = now;
        final long token = refreshToken.incrementAndGet();
        final boolean moving = !still;
        if (RefreshDebug.verbose()) {
            RefreshDebug.chat("gentle start: " + (near ? "frontier near" : "time fallback")
                    + (moving ? " (moving)" : "")
                    + " budget=" + VoxyMapConfig.GENTLE_BUDGET_MS_PER_10S.get() + "ms/10s",
                    ChatFormatting.DARK_GRAY);
        }
        loader.submit(() -> gentleRefresh(token, moving));
    }

    /** After a committed gentle refresh: back off when the frontier did not move away. */
    private void postGentleFrontierCheck() {
        if (mapOpen) return;
        boolean nearNow = hasUnexploredNear();
        if (nearNow) {
            frontierStall++;
            if (frontierStall >= 2) {
                frontierStall = 0;
                frontierBackoffUntil = System.currentTimeMillis()
                        + Math.max(5, VoxyMapConfig.FRONTIER_BACKOFF_SECONDS.get()) * 1000L;
                if (RefreshDebug.verbose()) {
                    RefreshDebug.chat("gentle backoff: frontier did not move away", ChatFormatting.DARK_GRAY);
                }
            }
        } else {
            frontierStall = 0;
            frontierBackoffUntil = 0;
        }
    }

    // ------------------------------------------------------------ disk cache
    private static Path cacheDir() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve("voxymap-cache");
    }

    /** One directory per world storage: map.vxm + color.vxc + state.properties. */
    private static Path worldCacheDir(Path storage) {
        return cacheDir().resolve(storage.getParent().getFileName().toString());
    }

    private static Path cacheFile(Path storage) {
        return worldCacheDir(storage).resolve("map.vxm");
    }

    /** Rendered colour cache: skips renderColor on the next launch. */
    private static Path colorCacheFile(Path storage) {
        return worldCacheDir(storage).resolve("color.vxc");
    }

    /** Per-section value hashes for incremental refreshes (see {@link VoxyIndex}). */
    private static Path indexFile(Path storage) {
        return worldCacheDir(storage).resolve("index.vxi");
    }

    /**
     * Loads the index only when it belongs to this exact snapshot. Anything else (missing file, old
     * version, different map geometry or stamp) disables incremental refresh until the next full
     * rebuild rewrites it.
     */
    private static VoxyIndex loadSectionIndex(Path storage, Snapshot s) {
        VoxyIndex idx = VoxyIndex.load(indexFile(storage));
        if (idx == null) return null;
        if (idx.stamp != s.stamp || idx.width != s.width || idx.height != s.height
                || idx.pixelBlocks != s.pixelBlocks || idx.minWX != s.minWX || idx.minWZ != s.minWZ
                || idx.maxLodLevel != lodCap()) {
            return null;
        }
        return idx;
    }

    private static void saveSectionIndex(Path storage, Snapshot s, VoxyIndex idx) {
        if (idx == null || s == null || idx.stamp != s.stamp) return;
        try {
            Files.createDirectories(worldCacheDir(storage));
            idx.save(indexFile(storage));
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    private static final int COLOR_CACHE_MAGIC = 0x56584331;
    /**
     * 3: the colour cache now records the snapshot stamp, so a cached colour buffer can never be
     * paired with a rebuilt snapshot again (that mismatch is what left black blocks on the map when
     * a refresh ran out of memory before it could re-render the colours).
     * 13: snapshot pixels change for enclosed water (merge invariant), so colours must re-render.
     * 14: snapshot pixels also change for buried-surface columns (all-air section lock).
     * 15: palette v7 changed every block slot, so colours must re-render.
     * 16: palette v8 (dry foliage) and the biome attribution fix change the rendered colours.
     */
    private static final int COLOR_CACHE_VERSION = 21;

    /** everything that changes the produced pixels; changing any of these invalidates the .vxc */
    private static String colorCacheKey(String style, int sea) {
        return style + "|" + sea + "|" + VoxyMapConfig.MAP_SCALE.get() + "|"
                + (contourOverride != null ? contourOverride : INSTANCE.contourOverlay) + "|"
                + VoxyMapConfig.IGNORE_PLANT_HEIGHT.get() + "|"
                + VoxyMapConfig.MIN_CONTOUR_AREA.get() + "|"
                + VoxyMapConfig.CONTOUR_DENSITY.get() + "|"
                + VoxyMapConfig.DRAW_HILLSHADE.get() + "|"
                + VoxyMapConfig.LIGHT_STRENGTH.get() + "|" + VoxyMapConfig.LIGHT_AMBIENT.get() + "|"
                + VoxyMapConfig.DRAW_WATER_DEPTH.get() + "|" + VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get() + "|"
                + VoxyMapConfig.MIN_MAX_RAMP.get() + "|" + VoxyMapConfig.WATER_BLUR.get() + "|"
                + VoxyMapConfig.WATER_BLUR_RADIUS.get() + "|" + VoxyMapConfig.WATER_BLUR_PASSES.get() + "|"
                + VoxyMapConfig.DENOISE.get() + "|" + VoxyMapConfig.FILL_HOLES.get()
                // the material palette / biome tint change the produced colours of the blocks style
                + (MapStyles.isBlocks(style)
                        ? "|p" + SurfaceClassTable.INSTANCE.version()
                        + (VoxyMapConfig.BIOME_COLORS.get() ? "|bc1" : "|bc0")
                        : "");
    }

    private static int[] loadColorCache(Path storage, Snapshot s, String style, int sea) {
        try {
            Path file = colorCacheFile(storage);
            if (!Files.isRegularFile(file)) return null;
            byte[] data = Files.readAllBytes(file);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            if (in.readInt() != COLOR_CACHE_MAGIC || in.readInt() != COLOR_CACHE_VERSION) return null;
            int w = in.readInt();
            int h = in.readInt();
            int pb = in.readInt();
            long stamp = in.readLong();
            String key = in.readUTF();
            int clen = in.readInt();
            // the colour cache is only valid for the exact snapshot it was rendered from: a rebuilt
            // snapshot (same dimensions!) whose re-render failed must not reuse the old colours
            if (w != s.width || h != s.height || pb != s.pixelBlocks || stamp != s.stamp
                    || !key.equals(colorCacheKey(style, sea))) return null;
            byte[] comp = new byte[clen];
            in.readFully(comp);
            byte[] raw = Zstd.decompress(comp, w * h * 4);
            if (raw == null || raw.length != w * h * 4) return null;
            int[] rgb = new int[w * h];
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(rgb);
            return rgb;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void saveColorCache(Path storage, Snapshot s, String style, int sea, int[] rgb) {
        try {
            Files.createDirectories(worldCacheDir(storage));
            ByteBuffer bb = ByteBuffer.allocate(rgb.length * 4).order(ByteOrder.LITTLE_ENDIAN);
            bb.asIntBuffer().put(rgb);
            byte[] comp = Zstd.compress(bb.array(), 3);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bos);
            out.writeInt(COLOR_CACHE_MAGIC);
            out.writeInt(COLOR_CACHE_VERSION);
            out.writeInt(s.width);
            out.writeInt(s.height);
            out.writeInt(s.pixelBlocks);
            out.writeLong(s.stamp);
            out.writeUTF(colorCacheKey(style, sea));
            out.writeInt(comp.length);
            out.write(comp);
            out.flush();
            Files.write(colorCacheFile(storage), bos.toByteArray());
        } catch (Throwable ignored) {
        }
    }

    private static void saveCache(Path storage, Snapshot s) {
        try {
            Files.createDirectories(worldCacheDir(storage));
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(bos);
            dos.writeInt(0x56584D31);
            dos.writeInt(CACHE_VERSION);
            dos.writeInt(s.width);
            dos.writeInt(s.height);
            dos.writeLong(s.minWX);
            dos.writeLong(s.minWZ);
            dos.writeInt(s.pixelBlocks);
            dos.writeLong(s.stamp);
            dos.writeInt(s.biomeNames.size());
            for (Map.Entry<Integer, String> e : s.biomeNames.entrySet()) {
                dos.writeInt(e.getKey());
                dos.writeUTF(e.getValue());
            }
            ByteBuffer raw = ByteBuffer.allocate(s.pixels.length * 8).order(ByteOrder.LITTLE_ENDIAN);
            raw.asLongBuffer().put(s.pixels);
            byte[] compressed = Zstd.compress(raw.array(), 3);
            dos.writeInt(compressed.length);
            dos.write(compressed);
            Path out = cacheFile(storage);
            Path tmp = out.resolveSibling(out.getFileName() + ".tmp");
            Files.write(tmp, bos.toByteArray());
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
            pruneCaches(worldCacheDir(storage));
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    /**
     * Keeps only the newest {@code cacheKeepCount} <em>worlds</em> and drops leftover {@code .tmp}
     * files (see {@link CachePrune} for the grouping rules and why one world is several
     * directories).
     *
     * @param currentWorldDir the world cache directory in use right now: neither it nor any other
     *                        dimension cache of the same save is deleted, even when that save is
     *                        older than the kept ones
     */
    private static void pruneCaches(Path currentWorldDir) {
        CachePrune.prune(cacheDir(), currentWorldDir, VoxyMapConfig.CACHE_KEEP_COUNT.get());
    }

    /**
     * Records which Voxy storage a cache directory belongs to (used by {@link CachePrune}) and tags
     * the other dimension caches of the same save once, so a dimension opened before this file
     * existed is not pruned away as an unrelated world.
     *
     * <p>Only the storage path is recorded: the dimension id itself is not needed (the storage path
     * already names the world and the dimension's directory) and asking for it would need a
     * version-specific {@code ResourceKey} accessor.</p>
     */
    /**
     * @return true when every dimension cache of this save is tagged afterwards (so pruning can
     *         trust the grouping); false when the sibling listing failed, in which case an untagged
     *         sibling would look like a separate world and could be pruned away
     */
    private static boolean writeWorldCacheMeta(Path storage) {
        if (storage == null) return true;
        CachePrune.writeMetaFile(worldCacheDir(storage), storage);
        Path voxyRoot = storage.getParent() == null ? null : storage.getParent().getParent();
        if (voxyRoot == null) return true;
        try (var stream = Files.list(voxyRoot)) {
            for (Path dimensionDir : (Iterable<Path>) stream::iterator) {
                if (!Files.isDirectory(dimensionDir)) continue;
                Path dimensionStorage = dimensionDir.resolve("storage");
                if (!Files.isDirectory(dimensionStorage)) continue;
                Path cacheDirOfDimension = worldCacheDir(dimensionStorage);
                if (!Files.isDirectory(cacheDirOfDimension)) continue;   // never opened: no cache
                if (Files.isRegularFile(cacheDirOfDimension.resolve(CachePrune.META_FILE))) continue;
                CachePrune.writeMetaFile(cacheDirOfDimension, dimensionStorage);
            }
        } catch (Throwable ignored) {
            return false;
        }
        return true;
    }


    private static Snapshot loadCache(Path storage) {
        try {
            Path f = cacheFile(storage);
            if (!Files.isRegularFile(f)) return null;
            byte[] data = Files.readAllBytes(f);
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(data));
            if (dis.readInt() != 0x56584D31 || dis.readInt() != CACHE_VERSION) return null;
            int w = dis.readInt();
            int h = dis.readInt();
            long mwx = dis.readLong();
            long mwz = dis.readLong();
            int pb = dis.readInt();
            long stamp = dis.readLong();
            // Voxy rewrites its RocksDB constantly (mtime always newer after a restart),
            // so an existing cache stays valid; the manual refresh forces a rebuild.
            int bioN = dis.readInt();
            Map<Integer, String> bio = new HashMap<>();
            for (int i = 0; i < bioN; i++) {
                int id = dis.readInt();
                bio.put(id, dis.readUTF());
            }
            int clen = dis.readInt();
            if (clen <= 0 || clen > data.length) return null;
            byte[] comp = new byte[clen];
            dis.readFully(comp);
            byte[] raw = Zstd.decompress(comp, w * h * 8);
            if (raw == null || raw.length != w * h * 8) return null;
            long[] px = new long[w * h];
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer().get(px);
            return new Snapshot(px, w, h, mwx, mwz, pb, bio, stamp);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------- storage IO

    /**
     * Resolves the storage of the dimension that is loaded now.
     *
     * <p>Voxy keeps one directory per world and dimension, named by a hash of the world seed and the
     * level key. Picking the first subdirectory was only correct while the world had a single
     * dimension: after a nether/end visit the alphabetical/first entry can be another dimension, and
     * the map then drew that dimension's LODs as if it were the overworld. The id is therefore asked
     * from Voxy itself ({@link VoxyWorldId}); guessing is only kept as a single-directory fallback for
     * setups where Voxy's identifier class is unavailable.</p>
     */
    private static Path findStorage() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return null;
        // A modded dimension is not mapped: resolve no storage for it, so the tile store, the
        // snapshot lane, the liquid-id scan and the live hook all see "no data" instead of drawing
        // that dimension's LODs as if it were the overworld.
        if (!isMapDimension(mc.level)) return null;
        Path base = null;
        if (mc.getSingleplayerServer() != null) {
            base = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).resolve("voxy");
        } else if (mc.getConnection() != null && mc.getConnection().getServerData() != null) {
            var info = mc.getConnection().getServerData();
            Path saves = mc.gameDirectory.toPath().resolve(".voxy").resolve("saves");
            base = saves.resolve(info.isRealm() ? "realms" : info.ip.replace(":", "_"));
        }
        if (base == null || !Files.isDirectory(base)) return null;

        List<Path> dirs = storageDirs(base);
        String worldId = VoxyWorldId.of(mc.level);
        if (worldId != null) {
            Path storage = base.resolve(worldId).resolve("storage");
            if (Files.isDirectory(storage)) {
                logStorageChoice(worldId, dirs);
                return storage;
            }
            // The identifier resolved, so this dimension genuinely has no data yet. Reporting that is
            // correct; guessing another directory would draw foreign terrain.
            LOGGER.info("voxymap: no voxy storage for {} (worldId={}, dirs={})",
                    mc.level.dimension(), worldId, dirNames(dirs));
            return null;
        }
        if (dirs.size() == 1) {
            logStorageChoice(dirs.get(0).getFileName().toString(), dirs);
            return dirs.get(0).resolve("storage");
        }
        if (!dirs.isEmpty()) {
            LOGGER.warn("voxymap: cannot tell which of {} voxy directories belongs to {}, skipping",
                    dirs.size(), mc.level.dimension());
        }
        return null;
    }

    /** Directories under {@code <voxy>} that actually hold a {@code storage/} (dimension stores). */
    private static List<Path> storageDirs(Path base) {
        List<Path> dirs = new ArrayList<>();
        try (var stream = Files.list(base)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                if (Files.isDirectory(p) && Files.isDirectory(p.resolve("storage"))) dirs.add(p);
            }
        } catch (Exception ignored) {
        }
        return dirs;
    }

    private static String dirNames(List<Path> dirs) {
        StringBuilder sb = new StringBuilder();
        for (Path dir : dirs) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(dir.getFileName());
        }
        return sb.toString();
    }

    /** Logs the resolved directory once per world so the id can be checked against the disk. */
    private static void logStorageChoice(String worldId, List<Path> dirs) {
        if (worldId.equals(loggedStorageId)) return;
        loggedStorageId = worldId;
        LOGGER.info("voxymap: voxy storage worldId={} dirs=[{}]", worldId, dirNames(dirs));
    }

    private Snapshot buildPixels(Path storage, long token) throws Exception {
        pendingBuiltIndex = null;
        int pixelBlocks = effectivePixelBlocks();
        int maxLodLevel = lodCap();
        if (!RocksBridge.available()) {
            throw new IllegalStateException("rocksdb unavailable: " + RocksBridge.error());
        }
        List<Object> handles = new ArrayList<>();
        Object db = RocksBridge.openReadOnly(storage.toString(), handles);
        // latest sequence at scan start: the incremental refresh can skip the whole scan when the
        // DB has not been written to since this scan (see VoxyIndex.dbSequence)
        long dbSequence = RocksBridge.latestSequence(db);
        try {
            Object sections = handles.get(1);
            Object mappings = handles.get(2);
            Map<Integer, String> biomeNames = new HashMap<>();
            Set<Long> loadedWaterIds = loadWaterIds(db, mappings, biomeNames);
            final Set<Long> waterIds = loadedWaterIds == null ? Set.of() : loadedWaterIds;
            waterIdsCache = waterIds;

            int totalSections = 0;
            int seen = 0;
            long minWXv = Long.MAX_VALUE, maxWXv = Long.MIN_VALUE;
            long minWZv = Long.MAX_VALUE, maxWZv = Long.MIN_VALUE;
            Object it = RocksBridge.newIterator(db, sections);
            try {
                RocksBridge.seekToFirst(it);
                while (RocksBridge.isValid(it)) {
                    byte[] kb = RocksBridge.key(it);
                    if (kb != null && kb.length == 8) {
                        long key = ByteBuffer.wrap(kb).order(ByteOrder.BIG_ENDIAN).getLong();
                        int lvl = (int) ((key >>> 60) & 0xF);
                        if (lvl <= maxLodLevel) {
                            totalSections++;
                            int scale = 1 << lvl;
                            int sx = (int) ((key << 36) >> 40);
                            int sz = (int) ((key << 12) >> 40);
                            long x0 = (long) sx * 32 * scale;
                            long z0 = (long) sz * 32 * scale;
                            minWXv = Math.min(minWXv, x0);
                            maxWXv = Math.max(maxWXv, x0 + 32L * scale);
                            minWZv = Math.min(minWZv, z0);
                            maxWZv = Math.max(maxWZv, z0 + 32L * scale);
                        }
                    }
                    if ((++seen & 2047) == 0) checkJob(token);
                    RocksBridge.next(it);
                }
            } finally {
                RocksBridge.close(it);
            }
            if (maxWXv == Long.MIN_VALUE) return null;
            // Guard against OutOfMemory: the analysis arrays peak at roughly 60 bytes per pixel on top
            // of the snapshot and colour buffers. Cap the accepted size by a fraction of the heap even
            // when the configured limit is larger (a forced load can still bypass this), then let the
            // player decide between the safe grid and forcing the load.
            final long limit = mapPixelLimit();
            int pb = pixelBlocks;
            long pad = GROW_MARGIN_BLOCKS;
            if (pad > 0) {
                long pw = (maxWXv - minWXv + 2 * pad + pb - 1) / pb;
                long ph = (maxWZv - minWZv + 2 * pad + pb - 1) / pb;
                if (pw * ph > limit) pad = 0; // padding would itself trip the memory guard
            }
            if (pad > 0) {
                minWXv -= pad;
                minWZv -= pad;
                maxWXv += pad;
                maxWZv += pad;
            }
            int gw = (int) ((maxWXv - minWXv + pb - 1) / pb);
            int gh = (int) ((maxWZv - minWZv + pb - 1) / pb);
            long pixelsEstimate = (long) gw * gh;
            if (pixelsEstimate > limit && !allowOversize) {
                int safe = Math.max(1, pb);
                while (safe < 8
                        && (long) ((maxWXv - minWXv + safe - 1) / safe) * ((maxWZv - minWZv + safe - 1) / safe) > limit) {
                    safe++;
                }
                long safePixels = (long) ((maxWXv - minWXv + safe - 1) / safe) * ((maxWZv - minWZv + safe - 1) / safe);
                oversizePixels = pixelsEstimate;
                oversizeLimit = limit;
                // 0 = even the coarsest grid does not fit: the dialog must not offer "load safely"
                oversizeSafePixelBlocks = safePixels <= limit ? safe : 0;
                return null;
            }
            long[] pix = new long[gw * gh];
            Arrays.fill(pix, LONG_EMPTY);
            // Parallel arrays for the per-section value-hash index (see VoxyIndex). Sized from the
            // pre-pass so no reallocation happens during the scan.
            long[] idxKeys = new long[Math.max(8, totalSections)];
            long[] idxHashes = new long[Math.max(8, totalSections)];
            int idxN = 0;

            int processedSections = 0;
            List<Future<Decoded>> futures = new ArrayList<>(BATCH);
            Object it2 = RocksBridge.newIterator(db, sections);
            try {
                RocksBridge.seekToFirst(it2);
                while (RocksBridge.isValid(it2)) {
                    byte[] kb = RocksBridge.key(it2);
                    if (kb != null && kb.length == 8) {
                        long key = ByteBuffer.wrap(kb).order(ByteOrder.BIG_ENDIAN).getLong();
                        int lvl = (int) ((key >>> 60) & 0xF);
                        if (lvl <= maxLodLevel) {
                            processedSections++;
                            byte[] val = RocksBridge.value(it2);
                            if (val != null && val.length > 16) {
                                if (idxN < idxKeys.length) {
                                    idxKeys[idxN] = key;
                                    idxHashes[idxN] = VoxyIndex.hashValue(val);
                                    idxN++;
                                }
                                final long fkey = key;
                                final byte[] fval = val;
                                futures.add(pool.submit(() -> decodeSection(fkey, fval, waterIds)));
                                if (futures.size() >= BATCH) {
                                    flush(futures, pix, gw, gh, minWXv, minWZv, pixelBlocks);
                                    futures.clear();
                                    checkJob(token);
                                    progress = Math.min(80, (int) ((long) processedSections * 80 / Math.max(1, totalSections)));
                                }
                            }
                        }
                    }
                    RocksBridge.next(it2);
                }
            } finally {
                RocksBridge.close(it2);
            }
            flush(futures, pix, gw, gh, minWXv, minWZv, pixelBlocks);
            checkJob(token);
            Snapshot result = new Snapshot(pix, gw, gh, minWXv, minWZv, pixelBlocks, biomeNames, System.nanoTime());
            // publish the index that belongs to this exact snapshot (see updateAsync)
            pendingBuiltIndex = idxN > 0
                    ? new VoxyIndex(result.stamp, dbSequence, result.minWX, result.minWZ,
                            result.width, result.height, result.pixelBlocks, maxLodLevel,
                            Arrays.copyOf(idxKeys, idxN), Arrays.copyOf(idxHashes, idxN))
                    : null;
            return result;
        } finally {
            for (Object h : handles) RocksBridge.close(h);
            RocksBridge.close(db);
        }
    }

    private record Decoded(long key, long[] cols) {
    }

    private void flush(List<Future<Decoded>> futures, long[] pixels, int w, int h, long minWXv, long minWZv, int pixelBlocks) throws Exception {
        for (Future<Decoded> f : futures) {
            Decoded d = f.get();
            if (d != null) flushSection(d.key(), d.cols(), pixels, w, h, minWXv, minWZv, pixelBlocks);
        }
    }

    private void flushSection(long key, long[] cols, long[] pixels, int w, int h, long minWXv, long minWZv, int pixelBlocks) {
        int lvl = (int) ((key >>> 60) & 0xF);
        int sy = (int) ((key << 4) >> 56);
        int sx = (int) ((key << 36) >> 40);
        int sz = (int) ((key << 12) >> 40);
        int scale = 1 << lvl;
        int sectionMinY = sy * 32 * scale;
        for (int c = 0; c < 1024; c++) {
            long packed = cols[c];
            if (packed == LONG_EMPTY) continue;
            boolean empty = packed == VoxyMerge.EMPTY_COLUMN;
            int top = empty ? 0 : (int) ((packed >>> 24) & 0xFFFF) - 32768;
            int floor = empty ? 0 : (int) (packed & 0xFFFF) - 32768;
            boolean topFluid = !empty && (packed & (1L << 52)) != 0;
            int biomeHere = empty ? 0 : (int) ((packed >>> 53) & 0x1FF);
            int slotHere = empty ? 0 : (int) ((packed >>> 40) & 0xFF);
            long wx0 = (long) (sx * 32 + (c & 31)) * scale;
            long wz0 = (long) (sz * 32 + (c >> 5)) * scale;
            int px0 = (int) ((wx0 - minWXv) / pixelBlocks);
            int px1 = (int) ((wx0 + scale - 1 - minWXv) / pixelBlocks);
            int pz0 = (int) ((wz0 - minWZv) / pixelBlocks);
            int pz1 = (int) ((wz0 + scale - 1 - minWZv) / pixelBlocks);
            for (int pz = pz0; pz <= pz1; pz++) {
                if (pz < 0 || pz >= h) continue;
                int row = pz * w;
                for (int px = px0; px <= px1; px++) {
                    if (px < 0 || px >= w) continue;
                    int idx = row + px;
                    if (empty) {
                        pixels[idx] = VoxyMerge.mergeEmptyColumn(pixels[idx], lvl, sectionMinY);
                    } else {
                        pixels[idx] = VoxyMerge.mergeColumn(pixels[idx], lvl, top, floor, topFluid, biomeHere, slotHere);
                    }
                }
            }
        }
    }

    /** Decodes one compressed RocksDB section into packed columns for the lazy tile loader. */
    public static long[] decodeSectionColumns(long key, byte[] val, Set<Long> waterIds) {
        Decoded d = decodeSection(key, val, waterIds);
        return d == null ? null : d.cols();
    }

    /**
     * Raw voxels of one compressed section: {@code data[(y << 10) | (z << 5) | x]}, {@code y} being
     * the section-local Y. A LUT index past the table is expanded as air (the same meaning the
     * column decoder gives it: nothing there).
     *
     * <p>Only the Nether roof rule uses this: it has to look at the whole column (solid runs and air
     * gaps), not just at the first solid below a gap, so it cannot work on packed columns.</p>
     */
    static long[] decodeSectionVoxels(byte[] val) {
        return SectionDecoder.voxels(val);
    }
    public Path currentStoragePath() {
        return snapStorage;
    }

    public Set<Long> waterIdsSnapshot() {
        return waterIdsCache;
    }

    public int maxLodLevel() {
        return lodCap();
    }

    private static Decoded decodeSection(long key, byte[] val, Set<Long> waterIds) {
        SectionDecoder.Result r = SectionDecoder.columns(key, val, waterIds,
                dimensionRules.buriedRule, dimensionRules.skipCeiling,
                id -> SurfaceClassTable.INSTANCE.slotOf(id));
        if (r == null) return null;
        if (r.fallbackCols() > 0) {
            // Diagnostic: sections decoded before the id_mappings class table was published bake the
            // FALLBACK grey slot into their pixels (recolouring cannot fix it, the tile must be
            // decoded again). Should stay at 0 with the mapping-ready gate in LiveTileStore.
            MapPerf.INSTANCE.fallbackSections.increment();
            MapPerf.INSTANCE.fallbackColumns.add(r.fallbackCols());
        }
        return new Decoded(key, r.cols());
    }

    /**
     * Scans {@code id_mappings}: liquid ids, biome names and the block-state material-class table.
     *
     * @return the liquid ids, or {@code null} when the scan failed (the caller may retry); an empty
     *         set is a valid result for a world whose mappings contain no liquid state
     */
    /** Result of a pure id_mappings scan; global tables are published only by the owning caller. */
    private static final class MappingScan {
        final Set<Long> waterIds;
        final SurfaceClassTable.MappingBuilder classSlots;
        final Map<Integer, String> biomeNames;

        MappingScan(Set<Long> waterIds, SurfaceClassTable.MappingBuilder classSlots,
                    Map<Integer, String> biomeNames) {
            this.waterIds = waterIds;
            this.classSlots = classSlots;
            this.biomeNames = biomeNames;
        }

        void publish() {
            classSlots.commit();
            if (!biomeNames.isEmpty()) {
                BiomeTintTable.INSTANCE.rebuild(biomeNames);
            }
        }
    }

    private static MappingScan scanWaterIds(Object db, Object mappings, Map<Integer, String> biomeNames) {
        Set<Long> out = new HashSet<>();
        // one extra pass over the same mapping entries builds the block-state -> material class
        // table used by every section decoder; published only after the whole scan succeeded
        SurfaceClassTable.MappingBuilder classSlots = SurfaceClassTable.INSTANCE.mappingBuilder();
        try {
            Object it = RocksBridge.newIterator(db, mappings);
            try {
                RocksBridge.seekToFirst(it);
                while (RocksBridge.isValid(it)) {
                    byte[] k = RocksBridge.key(it);
                    byte[] v = RocksBridge.value(it);
                    if (k != null && k.length == 4 && v != null) {
                        long be = ((long) (k[0] & 0xFF) << 24) | ((long) (k[1] & 0xFF) << 16)
                                | ((long) (k[2] & 0xFF) << 8) | (k[3] & 0xFF);
                        String text = unzipText(v);
                        if (text != null && ((be >>> 24) == 0x40)) {
                            classSlots.add(be & ((1L << 30) - 1), text);
                        }
                        if (text != null && ((be >>> 24) == 0x80)) {
                            int hi = text.indexOf("minecraft:");
                            if (hi < 0) hi = text.indexOf(':');
                            if (hi >= 0) {
                                int end = hi;
                                while (end < text.length()) {
                                    char ch = text.charAt(end);
                                    boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                                            || ch == '_' || ch == ':' || ch == '.' || ch == '-';
                                    if (!ok) break;
                                    end++;
                                }
                                String nm = text.substring(hi, end);
                                while (nm.endsWith(".")) nm = nm.substring(0, nm.length() - 1);
                                if (!nm.isEmpty()) {
                                    biomeNames.put((int) (be & ((1L << 30) - 1)), nm);
                                }
                            }
                        }
                        if (text != null && text.contains("minecraft:water") && !text.contains("cauldron")) {
                            out.add(be & ((1L << 30) - 1));
                        }
                    }
                    RocksBridge.next(it);
                }
            } finally {
                RocksBridge.close(it);
            }
        } catch (Exception e) {
            // report the failure instead of silently publishing a partial table: the caller can
            // retry (ensureWaterIdsAsync keeps waterIdsLoaded=false when this returns null)
            System.err.println("[voxymap] id_mappings scan failed: " + e);
            return null;
        }
        return new MappingScan(out, classSlots, biomeNames);
    }

    private static Set<Long> loadWaterIds(Object db, Object mappings, Map<Integer, String> biomeNames) {
        MappingScan scan = scanWaterIds(db, mappings, biomeNames);
        if (scan == null) return null;
        scan.publish();
        return scan.waterIds;
    }

    private static String unzipText(byte[] v) {
        try (GZIPInputStream g = new GZIPInputStream(new ByteArrayInputStream(v))) {
            byte[] out = g.readAllBytes();
            StringBuilder sb = new StringBuilder();
            for (byte b : out) {
                char c = (char) (b & 0xFF);
                sb.append(c >= 32 && c < 127 ? c : (c == 0 ? ' ' : '.'));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isWater(long voxel, Set<Long> waterIds) {
        return waterIds.contains((voxel >>> 27) & ((1L << 20) - 1));
    }

    // ------------------------------------------------------------- render

    /**
     * Colours a standalone tile (pixels + optional halo) with the full style pipeline:
     * hillshade, water blur, contours, adaptive ramp, coast darkening and biome-independent colour.
     * Runs on a controlled colour worker; terrain analysis/ramp state is thread-local so multiple
     * tile colour jobs can run concurrently without clobbering the global refresh cache.
     *
     * @param pixels packed columns, width*height, top-left at (minWX,minWZ)
     * @return ARGB colours, same dimensions
     */
    public int[] renderTileColor(long[] pixels, int width, int height, long minWX, long minWZ, int pixelBlocks) {
        if (pixels == null || width <= 0 || height <= 0) return null;
        TileColorState state = new TileColorState();
        tileColorState.set(state);
        try {
            Snapshot base = snap;
            int sea = seaLevel();
            if (base != null) {
                ensureGlobalRamp(base, sea);
                state.lo = globalLo;
                state.hi = globalHi;
                state.rampLo = globalRampLo;
                state.rampHi = globalRampHi;
            } else {
                // Tile-only mode: derive the ramp from the highest dry land already loaded in the
                // tile store. This restores the "landMaxRamp" option (previously the fixed world
                // build ceiling made the toggle ineffective).
                int worldMax = sea + 512;
                var level = Minecraft.getInstance().level;
                if (level != null) worldMax = Math.max(worldMax, level.getMaxY());
                LiveTileStore live = liveTiles;
                boolean maxRamp = VoxyMapConfig.MIN_MAX_RAMP.get() || VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get();
                int hi = worldMax;
                if (maxRamp && live != null) {
                    int knownMax = live.maxLandTop(sea);
                    hi = Math.max(sea + 40, knownMax);
                }
                state.lo = sea;
                state.hi = hi;
                state.rampLo = sea;
                state.rampHi = hi;
            }
            Snapshot s = new Snapshot(pixels, width, height, minWX, minWZ, pixelBlocks,
                    java.util.Map.of(), System.nanoTime());
            tileRenderToken.set(0L);
            try {
                return renderColor(s, style, sea, false);
            } finally {
                tileRenderToken.remove();
            }
        } finally {
            tileColorState.remove();
        }
    }

    /**
     * Computes the world-wide adaptive/min-max ramp once per snapshot. Tile colour jobs must use
     * these values instead of normalising each tile's own min/max (which produced visible ramps
     * and white patches on large mountains).
     */
    private void ensureGlobalRamp(Snapshot s, int sea) {
        String fp = terrainFingerprint();
        TerrainCache cached = terrainCache;
        if (cached != null && cached.snapshot == s && fp.equals(cached.fingerprint)) {
            globalLo = cached.lo;
            globalHi = cached.hi;
            globalRampLo = cached.rampLo;
            globalRampHi = cached.rampHi;
            globalRampSnap = s;
            globalRampFingerprint = fp;
            return;
        }
        if (globalRampSnap == s && fp.equals(globalRampFingerprint)) return;
        boolean adaptive = VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get();
        int lo = sea, hi = worldMaxY(sea + 820);
        int minH = Integer.MAX_VALUE, maxH = Integer.MIN_VALUE, n = 0;
        for (long p : s.pixels) {
            int top = rawTop(p);
            if (top == Integer.MIN_VALUE || rawWater(p)) continue;
            if (top < minH) minH = top;
            if (top > maxH) maxH = top;
            n++;
        }
        if (adaptive && n > 100 && maxH >= minH) {
            int bin = Math.max(1, (maxH - minH) / 1024 + 1);
            int bins = (maxH - minH) / bin + 1;
            int[] hist = new int[bins];
            for (long p : s.pixels) {
                int top = rawTop(p);
                if (top == Integer.MIN_VALUE || rawWater(p)) continue;
                hist[(top - minH) / bin]++;
            }
            int lowIdx = (int) (n * 0.01f);
            int highIdx = Math.min(n - 1, (int) (n * 0.99f));
            int acc = 0, loH = minH, hiH = maxH;
            boolean gotLo = false;
            for (int k = 0; k < bins; k++) {
                acc += hist[k];
                if (!gotLo && acc > lowIdx) {
                    loH = minH + k * bin;
                    gotLo = true;
                }
                if (acc > highIdx) {
                    hiH = minH + k * bin;
                    break;
                }
            }
            lo = loH;
            hi = hiH;
            if (hi - lo < 40) hi = lo + 40;
        }
        int rampLo = lo, rampHi = hi;
        if (VoxyMapConfig.MIN_MAX_RAMP.get() && maxH != Integer.MIN_VALUE && maxH - sea >= 40) {
            rampLo = sea;
            rampHi = maxH;
        }
        globalLo = lo;
        globalHi = hi;
        globalRampLo = rampLo;
        globalRampHi = rampHi;
        globalRampSnap = s;
        globalRampFingerprint = fp;
    }

    /** Render the colour grid off the render thread, then upload it on the client thread. */
    public void submitTileColor(int width, int height, long minWX, long minWZ, int pixelBlocks,
                                java.util.function.Consumer<int[]> done,
                                java.util.function.Supplier<long[]> haloSupplier,
                                java.util.function.BooleanSupplier stillValid) {
        final long submittedNs = System.nanoTime();
        final int tileWorld = LiveTileStore.TILE_PIXELS * Math.max(1, pixelBlocks);
        final int traceTx = (int) Math.floorDiv(minWX + 8L * pixelBlocks, (long) tileWorld);
        final int traceTz = (int) Math.floorDiv(minWZ + 8L * pixelBlocks, (long) tileWorld);
        tileColorInFlight.incrementAndGet();
        try {
            colorPool.submit(() -> {
                final long workStartNs = System.nanoTime();
                if (TileTrace.enabled()) TileTrace.timed(traceTx, traceTz, "color_wait", submittedNs, "loader-queue");
                try {
                    if (!stillValid.getAsBoolean()) {
                        if (TileTrace.enabled()) TileTrace.timed(traceTx, traceTz, "color_cancelled", submittedNs, "stale-before-work");
                        done.accept(null); // cancellation only clears colorPending; no main-thread UI work
                        return;
                    }
                    final long haloStartNs = System.nanoTime();
                    long[] pixels = haloSupplier.get();
                    if (TileTrace.enabled()) {
                        TileTrace.timed(traceTx, traceTz, "color_halo", haloStartNs,
                                "px=" + (pixels == null ? -1 : pixels.length));
                    }
                    if (!stillValid.getAsBoolean()) {
                        if (TileTrace.enabled()) TileTrace.timed(traceTx, traceTz, "color_cancelled", submittedNs, "stale-after-halo");
                        done.accept(null);
                        return;
                    }
                    int[] rgb = renderTileColor(pixels, width, height, minWX, minWZ, pixelBlocks);
                    if (TileTrace.enabled()) {
                        TileTrace.timed(traceTx, traceTz, "color_work", workStartNs,
                                "px=" + (rgb == null ? -1 : rgb.length));
                    }
                    Minecraft.getInstance().execute(() -> done.accept(rgb));
                } catch (Throwable t) {
                    if (TileTrace.enabled()) TileTrace.stage(traceTx, traceTz, "color_error", t.getClass().getSimpleName());
                    t.printStackTrace();
                    Minecraft.getInstance().execute(() -> done.accept(null));
                } finally {
                    tileColorInFlight.decrementAndGet();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            tileColorInFlight.decrementAndGet();
            done.accept(null);
        }
    }
    /**
     * Writes the map as a PNG (tile composite in 2D mode, the last rendered frame otherwise).
     *
     * <p>Uses {@link PngWriter} instead of {@code ImageIO}: an explored world covers far more pixels
     * than a single {@code BufferedImage} can hold (13000x13000 = 700 MiB of RGBA), and the previous
     * hard 64 Mpx cap made every export of a real map fail silently.</p>
     */
    public boolean exportPng(java.nio.file.Path out) {
        try {
            if (isTile2DMode()) return exportTilePng(out);
            ColorFrame f = colorFrame;
            if (f == null || f.width <= 0 || f.height <= 0) return exportFailed("no rendered frame");
            int w = f.width, h = f.height;
            int[] rgb = f.rgb;
            java.nio.file.Files.createDirectories(out.getParent());
            PngWriter.write(out, w, h, (y, rgba) -> {
                int row = y * w;
                for (int x = 0; x < w; x++) PngWriter.putArgb(rgba, x * 4, rgb[row + x]);
            });
            return true;
        } catch (Throwable t) {
            t.printStackTrace();
            return exportFailed(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** Tile-native PNG export: composites the currently loaded tile colours, row by row. */
    private boolean exportTilePng(java.nio.file.Path out) {
        LiveTileStore live = liveTiles;
        if (live == null || !live.hasBounds()) return exportFailed("no tile bounds to export");
        int minTx = live.minTileX(), maxTx = live.maxTileX();
        int minTz = live.minTileZ(), maxTz = live.maxTileZ();
        long wpx = (long) (maxTx - minTx + 1) * LiveTileStore.TILE_PIXELS;
        long hpx = (long) (maxTz - minTz + 1) * LiveTileStore.TILE_PIXELS;
        if (wpx <= 0 || hpx <= 0) return exportFailed("empty tile bounds");
        if (wpx > PngWriter.MAX_SIDE || hpx > PngWriter.MAX_SIDE || wpx * hpx > PngWriter.MAX_PIXELS) {
            return exportFailed("image too large: " + wpx + "x" + hpx + " (" + (wpx * hpx / 1_000_000L) + " Mpx)");
        }
        // One lookup pass instead of a per-row scan over every resident tile.
        java.util.HashMap<Long, LiveTileStore.LiveTile> resident = new java.util.HashMap<>();
        for (LiveTileStore.LiveTile tile : live.tilesView()) {
            if (tile.rgb != null) resident.put(tileKey(tile.tx, tile.tz), tile);
        }
        try {
            java.nio.file.Files.createDirectories(out.getParent());
            PngWriter.write(out, (int) wpx, (int) hpx, (y, rgba) -> {
                int tz = minTz + y / LiveTileStore.TILE_PIXELS;
                int lz = y % LiveTileStore.TILE_PIXELS;
                for (int tx = minTx; tx <= maxTx; tx++) {
                    LiveTileStore.LiveTile tile = resident.get(tileKey(tx, tz));
                    if (tile == null) continue;
                    int[] rgb = tile.rgb;
                    int rowBase = lz * LiveTileStore.TILE_PIXELS;
                    int outBase = (tx - minTx) * LiveTileStore.TILE_PIXELS * 4;
                    for (int x = 0; x < LiveTileStore.TILE_PIXELS; x++) {
                        PngWriter.putArgb(rgba, outBase + x * 4, rgb[rowBase + x]);
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            t.printStackTrace();
            return exportFailed(t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /** Same tile key packing as LiveTileStore (tx in the high 32 bits, tz in the low ones). */
    private static long tileKey(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }

    private static boolean exportFailed(String reason) {
        System.err.println("[voxymap] PNG export failed: " + reason);
        return false;
    }

    /** Release all map textures (frees ~560 MB of VRAM when the map is closed). */
    public void releaseTextures() {
        Minecraft mc = Minecraft.getInstance();
        LiveTileStore live = liveTiles;
        if (live != null) live.disposeTextures();
        releaseOne(mc, biomeTextureId);
        biomeTextureId = null;
        biomeImage = null;
        // derived label state must not survive the texture release (M2)
        clearBiomeLabels();
    }

    /**
     * Drops the GPU-side 3D tile buffers. Safe from any thread: the actual release is queued to
     * the render thread when this is not called from it (world-change paths run on the loader).
     */
    private static void clearGpu3DTiles() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return;
        if (mc.isSameThread()) {
            Gpu3DMap.clear();
        } else {
            mc.execute(Gpu3DMap::clear);
        }
    }

    /** Kept for callers that still use the generic name. */
    public void releaseAllTextures() {
        releaseTextures();
    }

    private static void releaseOne(Minecraft mc, Identifier id) {
        if (id == null) return;
        var texture = mc.getTextureManager().getTexture(id);
        if (texture != null) texture.close();
        mc.getTextureManager().release(id);
    }
    /**
     * Publishes a tile view for the current colour frame. Creating the store is cheap; individual
     * tile images/textures are cut lazily by {@link TileStore#getTile(int, int)}.
     */
    

    

    /**
     * Live overlay store. It shares the base snapshot's origin/pixel scale so tile indices line up;
     * if the base geometry changes the overlay is discarded (the next base build covers the area).
     */
    /** Feeds the 3D view with the same progressive tile loading used by 2D. */
    public void pump3DTiles(double centerX, double centerZ, int radiusTiles,
                            String style, int sea, int colorEpoch) {
        LiveTileStore live = ensure2DStore();
        if (live != null) {
            // 3D terrain tiles are small on screen even up close (and many at once): a moderate
            // repaint interval keeps live recolours from queueing up behind the 3D mesh builds.
            live.setLiveRepaintIntervalMs(1200);
            live.pumpFor3D(centerX, centerZ, radiusTiles, style, sea, colorEpoch);
        }
    }

    /**
     * Cheap accessor for code that runs every frame and only needs the store that already exists:
     * unlike {@link #getLiveTiles()} it never reaches {@code findStorage()} (directory IO). Render
     * thread only, because the store is created and disposed there.
     */
    public LiveTileStore currentLiveTiles() {
        return liveTiles;
    }

    public LiveTileStore getLiveTiles() {
        if (isTile2DMode()) return ensure2DStore();
        Snapshot s = snap;
        if (s == null) return null;
        LiveTileStore current = liveTiles;
        if (current != null && current.matches(s.minWX, s.minWZ, s.pixelBlocks)) {
            ColorFrame cf = colorFrame;
            if (cf != null && cf.width == s.width && cf.height == s.height) {
                current.setSeed(s.pixels, cf.rgb, s.width, s.height, s.minWX, s.minWZ, s.pixelBlocks, cf.epoch);
            }
            return current;
        }
        if (current != null) current.dispose();
        Path tileCache = snapStorage == null ? null : worldCacheDir(snapStorage).resolve("tiles");
        LiveTileStore next = new LiveTileStore(s.minWX, s.minWZ, s.pixelBlocks, tileCache);
        if (snapStorage != null) {
            next.setSource(new VoxyTileSource(snapStorage, s.minWX, s.minWZ, s.pixelBlocks,
                    lodCap(), this::waterIdsSnapshot,
                    tileCache == null ? null : tileCache.resolve("source-index.bin")));
        }
        ColorFrame f = colorFrame;
        if (f != null && f.width == s.width && f.height == s.height) {
            next.setSeed(s.pixels, f.rgb, s.width, s.height, s.minWX, s.minWZ, s.pixelBlocks, f.epoch);
        }
        liveTiles = next;
        return next;
    }

    /**
     * The 2D path owns its own origin (world 0,0 aligned by tile size) and does not wait for a
     * global Snapshot: tiles come from the per-tile cache or from Voxy storage on demand.
     */
    private LiveTileStore ensure2DStore() {
        Path storage = findStorage();
        int pb = effectivePixelBlocks();
        LiveTileStore current = liveTiles;
        if (current != null && current.matches(0L, 0L, pb)
                && (tile2dStorage == null ? storage == null : tile2dStorage.equals(storage))) {
            return current;
        }
        // Leaving a dimension: Voxy keeps one storage per dimension, so every piece of state that
        // was decoded from the previous store (liquid ids, biome names, labels, tiles, GPU meshes)
        // would be wrong for this one. The store itself is dropped by dropPerDimensionState().
        boolean dimensionSwitch = current != null && tile2dStorage != null && !tile2dStorage.equals(storage);
        if (dimensionSwitch) dropPerDimensionState();
        current = liveTiles;
        if (current != null) current.dispose();
        // Texture rebuilds for a hovered biome cache tile indices/biome ids of the old store.
        resetHoverState();
        Path cache = storage == null ? null
                : worldCacheDir(storage).resolve("tiles").resolve("pb" + pb);
        LiveTileStore next = new LiveTileStore(0L, 0L, pb, cache);
        if (storage != null) {
            next.setSource(new VoxyTileSource(storage, 0L, 0L, pb, lodCap(), this::waterIdsSnapshot,
                    cache == null ? null : cache.resolve("source-index.bin")));
        }
        next.setCacheReady(waterIdsLoaded);
        liveTiles = next;
        appliedTileRampVersion = next.rampVersion();
        lastTileRampRecolorMs = 0;
        biomeContentVersion = next.contentVersion();
        lastBiomeRefreshMs = System.currentTimeMillis();
        tile2dStorage = storage;
        // Name the storage this cache belongs to before pruning: pruning groups the dimension
        // caches of one save, and an untagged directory looks like a world of its own.
        boolean firstVisit = storage == null || storagesSeenThisSession.add(storage);
        if (storage != null) {
            // Prune only when the grouping is trustworthy: with an untagged sibling (listing
            // failed) CachePrune would treat that dimension as a world of its own and could delete
            // the current save's other dimension cache.
            if (writeWorldCacheMeta(storage)) {
                pruneCaches(worldCacheDir(storage));
            }
        }
        invalidateTileBiomeCache();
        // Freshness after open: the cheap snapshot reopen runs shortly after the first frames
        // (new writes become readable). A full index rebuild is only scheduled when the on-disk
        // index is stale; live sections keep the index current incrementally from then on.
        long nowOpen = System.currentTimeMillis();
        tileRescanNeeded = false;
        tileReopenAtMs = nowOpen + 2_000L;
        // The on-disk section index belongs to this storage and is reused as-is. A background key
        // scan is only worth it on the first visit in this session (the game may have been closed
        // while Voxy was still writing); another dimension cannot have changed this store, and
        // rescanning a multi-hundred-MB store made a plain dimension round trip feel like a reload.
        // First visit: a stale on-disk index is checked right away. A revisit keeps the periodic
        // 2-minute safety net armed (it is the only fallback when the live-section hook cannot
        // attach), it just skips the immediate rescan.
        tileResyncAtMs = firstVisit && next.sourceIndexFromStaleCache()
                ? nowOpen + 3_000L : nowOpen + 120_000L;
        lastTileRescanMs = 0L;
        ensureWaterIdsAsync();
        return next;
    }

    /**
     * Drops the state that belongs to the dimension the map was showing.
     *
     * <p>Voxy keeps one RocksDB per world <em>and</em> dimension, and the block-state ids in its
     * {@code id_mappings} table are assigned per store: measured on a real save, the overworld maps
     * {@code minecraft:water} to ids 70/82-85/138-141 while the nether store has <b>no</b> water
     * entry at all. Carrying the loaded set across a dimension change therefore either painted
     * random nether blocks as water or — after logging in inside the nether — left the overworld's
     * oceans dry. Every other table here is keyed by the same store identity.</p>
     */
    private void dropPerDimensionState() {
        // legacy snapshot lane (unreachable, but keep it consistent): per storage
        snap = null;
        snapStorage = null;
        sectionIndex = null;
        pendingBuiltIndex = null;
        colorFrame = null;
        lastRenderedStyle = null;
        dropAnalysisCaches();
        // liquid ids and biome names come from this dimension's id_mappings
        waterIdsLoaded = false;
        waterIdsCache = Set.of();
        // resident tiles (and their textures) plus the GPU terrain are per dimension as well; the
        // meshes are keyed by tile coordinates, which repeat between dimensions
        releaseLiveTiles();
        clearGpu3DTiles();
    }

    /**
     * When the highest known land point changes, every resident tile must be re-coloured with the
     * new ramp — an expensive full pass. Defer it until the map has stopped growing (no recent live
     * sections) and coalesce bursts, so loading a new world does not re-colour everything several
     * times per second.
     */
    private void maybeRecolorForTileRamp(LiveTileStore store, long now) {
        if (!(VoxyMapConfig.MIN_MAX_RAMP.get() || VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get())) {
            appliedTileRampVersion = store.rampVersion();
            return;
        }
        int version = store.rampVersion();
        if (version == appliedTileRampVersion) return;
        if (now - store.lastRampChangeMs() < 1_500L) return;
        if (now - lastTileRampRecolorMs < 3_000L) return;
        // While Voxy is still streaming new terrain, the maximum keeps moving: every full recolour
        // done now would be thrown away by the next sample. Wait for a quiet moment instead.
        if (now - lastLiveSectionMs < 1_500L) return;
        appliedTileRampVersion = version;
        lastTileRampRecolorMs = now;
        store.invalidateAllColors();
    }

    /**
     * Keeps the biome bookkeeping in sync while tiles update. The borders are baked per tile and
     * invalidate themselves through {@code textureDirty}, and the label sets are keyed by
     * {@link LiveTileStore#biomeVersion()}, so this must NOT bump the build generation any more:
     * doing that every 3 s discarded in-flight label builds and re-triggered full rebuilds (M3).
     */
    private void maybeRefreshTileBiome(LiveTileStore store, long now) {
        if (!biomeOverlay) {
            biomeContentVersion = store.contentVersion();
            return;
        }
        int version = store.contentVersion();
        if (version == biomeContentVersion) return;
        if (now - lastBiomeRefreshMs < 3000L) return;
        biomeContentVersion = version;
        lastBiomeRefreshMs = now;
    }

    /** Keep the old overlay visible while a fresh snapshot/labels are built in the background. */
    private void markTileBiomeStale() {
        biomeEdgeVersion = 0;
        biomeBuildGeneration++;
        nextTileBiomeAttemptMs = 0L;
    }

    /** Drops the tile-derived biome overlay so a new map scale/store rebuilds it. */
    private void invalidateTileBiomeCache() {
        Minecraft mc = Minecraft.getInstance();
        releaseOne(mc, biomeTextureId);
        biomeTextureId = null;
        biomeImage = null;
        biomeEdgeVersion = 0;
        clearBiomeLabels();
        biomeBuildGeneration++;
    }

    /** Loads the Voxy liquid ids from an already-open database (used by VoxyTileSource). */
    public static Set<Long> loadWaterIdsFromDb(Object db, Object mappings) {
        // Pure scan: the caller may be an old dimension's tile source worker. Global class/biome
        // tables are published only by MapData's owner-checked mapping scan.
        MappingScan scan = scanWaterIds(db, mappings, new HashMap<>());
        // a failed scan must not look like "this world has no liquids"
        return scan == null ? Set.of() : scan.waterIds;
    }

    /** Loads the Voxy liquid id set without building the global Snapshot (needed by live tiles). */
    public void ensureWaterIdsAsync() {
        ensureWaterIdsAsync(false, false);
    }

    /**
     * Debug aid for {@code debugMissingBlocks}: re-reads {@code id_mappings} so the missing-block
     * report is rebuilt as soon as the option is switched on instead of after the next map open or
     * refresh. No-op while another scan is already running.
     */
    public void rescanMappings() {
        ensureWaterIdsAsync(true, false);
    }

    /**
     * @param force re-read {@code id_mappings} even when it was loaded before. Voxy appends mappings
     *              for block states it meets after the map first opened; a refresh has to pick those
     *              up, otherwise columns decoded with the old table keep slot 0 (FALLBACK grey).
     * @param dropAll discard every tile/cache after the scan (manual refresh); when false the old
     *                tiles stay visible and only the recorded dirty tiles are re-queried.
     */
    private void ensureWaterIdsAsync(boolean force, boolean dropAll) {
        Path storage = findStorage();
        if (storage == null) return;
        // A running scan for this same store is already the authoritative one. A scan for a
        // different store (we changed dimension/world) must be superseded, not left blocking the
        // new dimension's mappings until it finishes.
        if (waterIdsLoading && storage.equals(mappingScanStorage)) return;
        if (waterIdsLoaded && !force) return;
        if (force) waterIdsLoaded = false;
        final long scanId = ++mappingScanId;
        mappingScanStorage = storage;
        waterIdsLoading = true;
        mappingScanStartedMs = System.currentTimeMillis();
        final boolean drop = dropAll;
        final Path scanStorage = storage;
        loader.submit(() -> {
            List<Object> handles = new ArrayList<>();
            Object db = null;
            boolean scheduled = false;
            try {
                db = RocksBridge.openReadOnly(storage.toString(), handles);
                if (db != null && handles.size() >= 3) {
                    HashMap<Integer, String> names = new HashMap<>();
                    MappingScan scan = scanWaterIds(db, handles.get(2), names);
                    if (scan == null) {
                        // Mapping scan failed: leave waterIdsLoaded=false so a later refresh retries
                        // instead of rendering every liquid as dry forever.
                        System.err.println("[voxymap] id_mappings scan failed; liquid ids will retry");
                    } else {
                        scheduled = true;
                        Minecraft.getInstance().execute(() -> publishMappingScan(scanId, scanStorage, scan, drop));
                    }
                }
            } catch (Throwable t) {
                // water ids are advisory; leave the previous/empty set
            } finally {
                for (Object h : handles) RocksBridge.close(h);
                RocksBridge.close(db);
                if (!scheduled && scanId == mappingScanId) waterIdsLoading = false;
            }
        });
    }

    /** Publishes a completed mapping scan on the client thread only if it still owns the screen. */
    private void publishMappingScan(long scanId, Path scanStorage, MappingScan scan, boolean drop) {
        if (scanId != mappingScanId) return;
        Path current = findStorage();
        if (current == null || !scanStorage.equals(current)) {
            // The dimension/world changed while the scan was running. Block-state ids and biome
            // names are per-store: publishing them would corrupt the new dimension's decoding.
            if (TileTrace.enabled()) {
                TileTrace.stage(-1, -1, "mappings_stale_dimension", "");
            }
            waterIdsLoading = false;
            return;
        }
        // Commit/rebuild globally only now that the result belongs to the active store. Doing this
        // inside the loader task used to leak the old dimension's tables even when the result was
        // discarded below.
        scan.publish();
        tileBiomeNames = scan.biomeNames;
        biomeKeyCache.clear();
        waterIdsCache = scan.waterIds;
        waterIdsLoaded = true;
        waterIdsLoading = false;
        LiveTileStore store = liveTiles;
        if (store != null) {
            if (drop) {
                // Manual refresh: discard every tile and both caches, since they may have been
                // decoded with a stale mapping table.
                store.dropAllTiles(false);
                store.clearCacheFiles();
                store.invalidateSourceIndex();
            }
            // A mapping-table load is NOT a reason to drop tiles: source decodes already read
            // their own liquid ids (VoxyTileSource) and live decoding is gated on the mapping
            // readiness flag, so dropping every tile here only wasted the first second of work.
            store.setCacheReady(true);
            if (fallbackReloadPending) {
                // This scan was triggered by a decode that hit unknown block states. The refreshed
                // table may now know them: re-decode those tiles once so grey patches go away.
                fallbackReloadPending = false;
                store.markFallbackTilesForRefresh();
            }
        }
        if (mapOpen) processPendingDirtyTiles();
    }

    /** True once the mapping/biome scan has completed and live sections can be decoded safely. */
    public boolean isLiveDecodeReady() {
        return waterIdsLoaded;
    }

    /**
     * True once the {@code id_mappings} scan has published the surface-class / biome tables. Source
     * tile decoding MUST wait for this: a section decoded before it bakes the grey FALLBACK class
     * slot into its pixels and only a re-decode can fix it.
     */
    public boolean isMappingReady() {
        return waterIdsLoaded;
    }

    /**
     * Gate for tile decoding and colouring. Opens when the mapping scan completed, or after a 5 s
     * timeout so a failed scan cannot keep the map blank forever (the fallback then renders the
     * same way the old code did, and a later refresh retries the scan).
     */
    public boolean isTileDecodeReady() {
        if (DEBUG_DISABLE_FALLBACK_FIX) return true;
        if (waterIdsLoaded) return true;
        long started = mappingScanStartedMs;
        return started > 0L && System.currentTimeMillis() - started > 5_000L;
    }

    /**
     * Called when freshly decoded pixels contain unknown surface classes (slot 0). On a fresh world
     * Voxy keeps adding new block states to {@code id_mappings} while it generates chunks, so a scan
     * taken at map-open time goes stale within seconds and later decodes bake FALLBACK grey into
     * their pixels. Reloading the mapping table and re-decoding the affected tiles fixes the patches
     * instead of leaving them grey until a manual refresh.
     */
    public void onFallbackDecoded() {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isSameThread()) {
            // The live-section worker can hit a FALLBACK-slot section; everything below reads client
            // state (findStorage / mc.level), so bounce it to the client thread instead of racing a
            // world teardown.
            mc.execute(this::onFallbackDecoded);
            return;
        }
        if (DEBUG_DISABLE_FALLBACK_FIX) return;
        long now = System.currentTimeMillis();
        if (waterIdsLoading) return;
        if (now - lastMappingReloadMs < 3_000L) return;
        lastMappingReloadMs = now;
        fallbackReloadPending = true;
        ensureWaterIdsAsync(true, false);
    }

    /** Resident tiles whose pixels contain FALLBACK columns (0 when everything is resolved). */
    public int fallbackTileCount() {
        LiveTileStore store = liveTiles;
        return store == null ? 0 : store.fallbackTileCount();
    }

    /** FALLBACK tiles visible in the last frame (what a screenshot can actually show). */
    public int fallbackVisibleTileCount() {
        LiveTileStore store = liveTiles;
        return store == null ? 0 : store.fallbackVisibleTileCount();
    }

    /**
     * Records a changed section as dirty tiles. Called from Voxy's worker while the map is closed or
     * before the mapping scan finished; only tile keys are kept, never voxel data.
     */
    public void noteDirtySection(long key) {
        if (pendingDirtyOverflow) return;
        if (!isMapDimension()) return;
        int lvl = (int) ((key >>> 60) & 0xF);
        int scale = 1 << lvl;
        int sx = (int) ((key << 36) >> 40);
        int sz = (int) ((key << 12) >> 40);
        int pb = effectivePixelBlocks();
        long wx0 = (long) sx * 32 * scale;
        long wz0 = (long) sz * 32 * scale;
        int px0 = (int) Math.floorDiv(wx0, pb);
        int pz0 = (int) Math.floorDiv(wz0, pb);
        int px1 = (int) Math.floorDiv(wx0 + 32L * scale - 1, pb);
        int pz1 = (int) Math.floorDiv(wz0 + 32L * scale - 1, pb);
        int tx0 = Math.floorDiv(px0, LiveTileStore.TILE_PIXELS);
        int tz0 = Math.floorDiv(pz0, LiveTileStore.TILE_PIXELS);
        int tx1 = Math.floorDiv(px1, LiveTileStore.TILE_PIXELS);
        int tz1 = Math.floorDiv(pz1, LiveTileStore.TILE_PIXELS);
        for (int tz = tz0; tz <= tz1; tz++) {
            for (int tx = tx0; tx <= tx1; tx++) {
                if (pendingDirtyTiles.size() >= MAX_PENDING_DIRTY_TILES) {
                    pendingDirtyOverflow = true;
                    pendingDirtyTiles.clear();
                    return;
                }
                pendingDirtyTiles.add(((long) tx << 32) | (tz & 0xFFFFFFFFL));
            }
        }
    }

    /**
     * Refreshes the recorded tiles through the same source path as a manual refresh, after the
     * mapping scan made decoding authoritative. Old textures stay on screen until each fill lands.
     */
    private void processPendingDirtyTiles() {
        if (!mapOpen || !isTile2DMode() || !waterIdsLoaded) return;
        if (pendingDirtyTiles.isEmpty() && !pendingDirtyOverflow) return;
        LiveTileStore store = ensure2DStore();
        // Marking up to 8192 tiles and invalidating the source index must not run on the render
        // thread; the loader is single-threaded and the flags are volatile.
        loader.submit(() -> {
            if (!mapOpen || liveTiles != store) return;
            boolean overflow = pendingDirtyOverflow;
            pendingDirtyOverflow = false;
            Long[] tiles = pendingDirtyTiles.toArray(new Long[0]);
            pendingDirtyTiles.clear();
            if (tiles.length == 0 && !overflow) return;
            store.invalidateSourceIndex();
            if (overflow) {
                store.markAllSourceUnfilled();
            } else {
                store.markTilesForSourceRefresh(tiles);
            }
            // Do not re-query every tile here: the background rebuild swaps the new index in shortly
            // and consumeIndexSwapped() then marks all resident tiles stale exactly once.
            tileRescanNeeded = false;
            tileResyncAtMs = 0L;
            tileReopenAtMs = System.currentTimeMillis();
        });
    }

    /** True once the render thread has created the live tile store for the current snapshot. */
    public boolean hasLiveStore() {
        return liveTiles != null;
    }

    /** Consumer for the Voxy live-section bridge (called on its worker thread). */
    public void onLiveSection(long key, long[] raw) {
        if (!VoxyMapConfig.LIVE_TILES.get()) return;
        // A modded dimension is not mapped; its sections must never reach the tile pixels (the store
        // for such a dimension has no source, so a live merge would be the only thing drawing it).
        if (!isMapDimension()) return;
        lastLiveSectionMs = System.currentTimeMillis();
        MapPerf.INSTANCE.liveSections.increment();
        LiveTileStore store = liveTiles;
        if (isTile2DMode()) {
            if (store == null || !store.matches(0L, 0L, effectivePixelBlocks())) return;
            store.applySection(key, raw, waterIdsCache);
            // New sections are newer than the source snapshot: request one cheap reopen so the
            // on-demand source can fill the new area too. Full index rescans are not needed any
            // more (the live key was merged into the index by applySection).
            tileRescanNeeded = true;
            return;
        }
        Snapshot s = snap;
        if (s == null) return;
        // Never create/dispose stores (and their GPU textures) from the Voxy worker thread.
        // The render thread owns store creation; until it has caught up, new sections are dropped.
        if (store == null || !store.matches(s.minWX, s.minWZ, s.pixelBlocks)) return;
        store.applySection(key, raw, waterIdsCache);
    }

    private void releaseLiveTiles() {
        LiveTileStore current = liveTiles;
        liveTiles = null;
        tile2dStorage = null;
        resetHoverState();
        tileResyncAtMs = 0;
        tileReopenAtMs = 0;
        tileRescanNeeded = false;
        lastTileRescanMs = 0L;
        waterIdsLoaded = false;
        waterIdsCache = Set.of();
        pendingDirtyTiles.clear();
        pendingDirtyOverflow = false;
        if (current != null) current.dispose();
    }
    // ------------------------------------------------------- hovered biome highlight

    private final AtomicInteger hoverGen = new AtomicInteger();
    private volatile int hoverBiomeId;
    private volatile boolean hoverActive;
    private volatile int hoverVersion;
    private volatile java.util.Set<Long> hoverTiles = java.util.Set.of();
    private volatile Snapshot hoverCoarse;
    private volatile int hoverCoarseVersion = -1;
    private volatile long hoverNextAtMs;
    private volatile int hoverPendingX = Integer.MIN_VALUE, hoverPendingZ = Integer.MIN_VALUE;

    /** True while a biome is highlighted (the biome overlay draws the tint per tile). */
    public boolean hoverActive() {
        return hoverActive;
    }

    public int hoverBiomeId() {
        return hoverBiomeId;
    }

    /** Identity of the current highlight (0 = none); the 3D atlas keys off this. */
    public int hoverToken() {
        return hoverActive ? hoverBiomeId + 1 : 0;
    }

    public int hoverHighlightVersion() {
        return hoverVersion;
    }

    /** Tiles that contain at least one pixel of the highlighted biome (texture/atlas refresh set). */
    public java.util.Set<Long> hoverAffectedTiles() {
        return hoverTiles;
    }

    /**
     * Highlights every loaded pixel of the biome under the cursor (biome overlay only).
     *
     * <p>The tint is baked into the same per-tile texture that draws the biome border, so nothing is
     * drawn as a separate overlay quad: the 2D path cannot drift out of alignment and the highlight
     * costs nothing per frame. Only the tiles that contain the biome (old set + new set) are marked
     * for a texture rebuild; the 3D atlas compares the biome id directly.</p>
     */
    public void updateHoverHighlight(final int worldX, final int worldZ) {
        LiveTileStore live = liveTiles;
        if (!biomeOverlay || live == null || !live.hasBounds()) {
            clearHoverHighlight();
            return;
        }
        if (worldX == hoverPendingX && worldZ == hoverPendingZ) return;
        long now = System.currentTimeMillis();
        if (now < hoverNextAtMs) return;
        hoverPendingX = worldX;
        hoverPendingZ = worldZ;
        hoverNextAtMs = now + 150L;
        final int pb = Math.max(1, live.pixelBlocks());
        final long minWX = live.tileMinWX(0), minWZ = live.tileMinWZ(0);
        int gpx = (int) Math.floorDiv(worldX - minWX, pb);
        int gpz = (int) Math.floorDiv(worldZ - minWZ, pb);
        LiveTileStore.LiveTile probe = live.get(gpx >> 8, gpz >> 8);
        if (probe == null || probe.pixels == null) {
            clearHoverHighlight();
            return;
        }
        final int biome = biomeOf(probe.pixels[((gpz & 255) << 8) | (gpx & 255)]);
        if (hoverActive && biome == hoverBiomeId) return;
        final int gen = hoverGen.incrementAndGet();
        loader.submit(() -> {
            try {
                Snapshot coarse = hoverCoarse;
                int version = live.biomeVersion();
                if (coarse == null || hoverCoarseVersion != version) {
                    coarse = live.buildCoarseBiomeSnapshot(0, tileBiomeNames);
                    if (coarse == null) return;
                    hoverCoarse = coarse;
                    hoverCoarseVersion = version;
                }
                final Snapshot grid = coarse;
                final int step = Math.max(1, grid.pixelBlocks);
                long tileBlocks = (long) LiveTileStore.TILE_PIXELS * pb;
                java.util.HashSet<Long> affected = new java.util.HashSet<>();
                for (int z = 0; z < grid.height; z++) {
                    int tz = (int) Math.floorDiv(grid.minWZ + (long) z * step, tileBlocks);
                    int row = z * grid.width;
                    for (int x = 0; x < grid.width; x++) {
                        long packed = grid.pixels[row + x];
                        if (packed == VoxyMerge.LONG_EMPTY || biomeOf(packed) != biome) continue;
                        int tx = (int) Math.floorDiv(grid.minWX + (long) x * step, tileBlocks);
                        affected.add(((long) tx << 32) ^ (tz & 0xFFFFFFFFL));
                    }
                }
                final java.util.Set<Long> finalAffected = affected;
                Minecraft.getInstance().execute(() -> {
                    if (gen != hoverGen.get() || live != liveTiles) return;
                    java.util.HashSet<Long> refresh = new java.util.HashSet<>(hoverTiles);
                    refresh.addAll(finalAffected);
                    hoverBiomeId = biome;
                    hoverActive = true;
                    hoverTiles = finalAffected;
                    hoverVersion++;
                    live.invalidateHoverTextures(refresh);
                });
            } catch (Throwable t) {
                t.printStackTrace();
            }
        });
    }

    /** Drops all hover state and invalidates in-flight hover workers without touching GPU state. */
    private void resetHoverState() {
        hoverGen.incrementAndGet();
        hoverActive = false;
        hoverBiomeId = 0;
        hoverTiles = java.util.Set.of();
        hoverCoarse = null;
        hoverCoarseVersion = -1;
        hoverNextAtMs = 0L;
        hoverPendingX = Integer.MIN_VALUE;
        hoverPendingZ = Integer.MIN_VALUE;
        hoverVersion++;
    }

    public void clearHoverHighlight() {
        if (!hoverActive) return;
        hoverGen.incrementAndGet();
        hoverActive = false;
        hoverBiomeId = 0;
        hoverPendingX = Integer.MIN_VALUE;
        hoverPendingZ = Integer.MIN_VALUE;
        java.util.Set<Long> old = hoverTiles;
        hoverTiles = java.util.Set.of();
        hoverVersion++;
        LiveTileStore live = liveTiles;
        if (live != null) live.invalidateHoverTextures(old);
    }
    /** Build the 1-bit biome boundary mask + labels on the loader thread (overlay only). */
    /**
     * Stable label set: labels are computed once over the whole loaded tile store and keep their
     * world anchors while the camera pans. Viewport-based anchors moved whenever the clipped
     * region changed, which is why labels appeared to slide.
     */
    public void ensureBiomeLabelsGlobal() {
        LiveTileStore live = liveTiles;
        if (live == null || !live.hasBounds()) return;
        if (!biomeLabelsWanted) return;
        int version = live.biomeVersion();
        if (biomeLabelsGlobalReady && biomeLabelsGlobalVersion == version) return;
        long now = System.currentTimeMillis();
        if (!biomeLabelsLikelyVisible(live)) return;
        if (now < nextBiomeFullAttemptMs) {
            // a previous whole-store build failed or was too large: keep the labels alive through
            // the bounded viewport path while the full build backs off
            ensureBiomeLabelsViewportFallback(live);
            return;
        }
        if (now - lastBiomeLabelBuildMs < BIOME_LABEL_BUILD_INTERVAL_MS) return;
        if (!buildingBiome.compareAndSet(false, true)) return;
        lastBiomeLabelBuildMs = now;
        final int epochAtStart = worldEpoch;
        final int generationAtStart = biomeBuildGeneration;
        final Map<Integer, String> names = tileBiomeNames;
        loader.submit(() -> {
            try {
                Snapshot s = biomeLabelsFullAllowed(live) ? live.buildSnapshot(names) : null;
                if (s == null || (long) s.width * s.height > BIOME_LABEL_MAX_PIXELS) {
                    // The full-resolution store does not fit the label budget. A viewport-clipped
                    // snapshot used to be the fallback, but a region cut by the clip is anchored
                    // differently depending on where the clip sits, which made labels slide while
                    // panning. Sample the whole store coarsely instead: the anchors are then a pure
                    // function of the stored data.
                    s = live.buildCoarseBiomeSnapshot(0, names);
                }
                if (s == null) {
                    nextBiomeFullAttemptMs = System.currentTimeMillis() + 5_000L;
                    buildingBiome.set(false);
                    return;
                }
                int pbStore = Math.max(1, live.pixelBlocks());
                int[] labels = buildBiomeLabels(s, scaledLabelMinArea(s.pixelBlocks, pbStore));
                // snapshot pixels -> map pixels (1 map pixel = store pixelBlocks blocks); the coarse
                // path has a much larger s.pixelBlocks, so both paths share this conversion
                for (int i = 0; i + 2 < labels.length; i += 3) {
                    long wx = s.minWX + (long) labels[i] * s.pixelBlocks;
                    long wz = s.minWZ + (long) labels[i + 1] * s.pixelBlocks;
                    labels[i] = (int) Math.floorDiv(wx, pbStore);
                    labels[i + 1] = (int) Math.floorDiv(wz, pbStore);
                }
                final int[] finalLabels = labels;
                // deliberately no `final Snapshot snapshot = s` capture: the pixel array must be
                // collectable as soon as the label array is built (B1)
                Minecraft.getInstance().execute(() -> {
                    try {
                        if (epochAtStart != worldEpoch || liveTiles != live
                                || generationAtStart != biomeBuildGeneration) return;
                        biomeLabelsFlat = finalLabels;
                        biomeLabelsSnapshot = null;
                        biomeLabelsRegionReady = false;
                        biomeLabelsGlobalReady = true;
                        // re-sample after the build (M3): publishing the version observed before the
                        // build guaranteed one extra full rebuild whenever data changed meanwhile
                        biomeLabelsGlobalVersion = live.biomeVersion();
                    } finally {
                        buildingBiome.set(false);
                    }
                });
            } catch (Throwable t) {
                nextBiomeFullAttemptMs = System.currentTimeMillis() + 5_000L;
                buildingBiome.set(false);
                t.printStackTrace();
            }
        });
    }

    /**
     * Labels-only variant: biome borders are now derived per tile, so 2D/3D only need the label
     * anchors for the current viewport. This never allocates a viewport-sized edge texture.
     *
     * <p>Used as the fallback for {@link #ensureBiomeLabelsGlobal()} when the whole store is too
     * large for a full snapshot (and available to any caller that has a map-pixel viewport).</p>
     */
    public void ensureBiomeLabels(int centerPxX, int centerPzX, int halfW, int halfH) {
        if (!biomeLabelsWanted) return;
        int reqHalfW = Math.max(32, Math.min(2048, halfW));
        int reqHalfH = Math.max(32, Math.min(2048, halfH));
        LiveTileStore live = liveTiles;
        if (live == null) return;
        int version = live.biomeVersion();
        boolean sameView = centerPxX == biomeLabelsViewCenterPxX
                && centerPzX == biomeLabelsViewCenterPzX
                && reqHalfW == biomeLabelsViewHalfW && reqHalfH == biomeLabelsViewHalfH;
        if (biomeLabelsRegionReady && biomeLabelsRegionVersion == version && sameView) return;
        if ((long) (reqHalfW * 2) * (reqHalfH * 2) > BIOME_LABEL_MAX_PIXELS) return;
        long now = System.currentTimeMillis();
        if (now < nextTileBiomeAttemptMs) return;
        if (now - lastBiomeLabelBuildMs < BIOME_LABEL_BUILD_INTERVAL_MS) return;
        if (!buildingBiome.compareAndSet(false, true)) return;
        lastBiomeLabelBuildMs = now;
        final int epochAtStart = worldEpoch;
        final int generationAtStart = biomeBuildGeneration;
        final Map<Integer, String> names = tileBiomeNames;
        final int reqCenterX = centerPxX, reqCenterZ = centerPzX;
        loader.submit(() -> {
            try {
                Snapshot s = live.buildSnapshotRegion(reqCenterX, reqCenterZ, reqHalfW, reqHalfH, names);
                if (s == null) {
                    nextTileBiomeAttemptMs = System.currentTimeMillis() + 5_000L;
                    buildingBiome.set(false);
                    return;
                }
                int[] labels = buildBiomeLabels(s);
                int offX = (int) Math.floorDiv(s.minWX, s.pixelBlocks);
                int offZ = (int) Math.floorDiv(s.minWZ, s.pixelBlocks);
                for (int i = 0; i + 2 < labels.length; i += 3) {
                    labels[i] += offX;
                    labels[i + 1] += offZ;
                }
                final int[] finalLabels = labels;
                // no Snapshot capture in the callback: the region pixels are build input only
                Minecraft.getInstance().execute(() -> {
                    try {
                        if (epochAtStart != worldEpoch || liveTiles != live
                                || generationAtStart != biomeBuildGeneration) return;
                        biomeLabelsFlat = finalLabels;
                        biomeLabelsSnapshot = null;
                        biomeLabelsGlobalReady = false;
                        biomeLabelsRegionReady = true;
                        biomeLabelsRegionVersion = live.biomeVersion();
                        biomeLabelsViewCenterPxX = reqCenterX;
                        biomeLabelsViewCenterPzX = reqCenterZ;
                        biomeLabelsViewHalfW = reqHalfW;
                        biomeLabelsViewHalfH = reqHalfH;
                    } finally {
                        buildingBiome.set(false);
                    }
                });
            } catch (Throwable t) {
                nextTileBiomeAttemptMs = System.currentTimeMillis() + 5_000L;
                buildingBiome.set(false);
                t.printStackTrace();
            }
        });
    }

    /**
     * Derives a bounded label viewport from the tiles the renderer drew in the current frame and
     * asks the region path for labels. The centre is quantised to a world-aligned cell so panning
     * inside one cell cannot queue a rebuild per frame; the region is shrunk towards the memory
     * budget if the viewport is large (labels outside the region are simply not drawn).
     */
    private void ensureBiomeLabelsViewportFallback(LiveTileStore live) {
        if (!live.visibleTileBounds(biomeViewportBounds)) return;
        int pb = Math.max(1, live.pixelBlocks());
        int tx0 = biomeViewportBounds[0], tz0 = biomeViewportBounds[1];
        int tx1 = biomeViewportBounds[2], tz1 = biomeViewportBounds[3];
        int minPxX = (int) Math.floorDiv(live.tileMinWX(tx0), pb);
        int minPxZ = (int) Math.floorDiv(live.tileMinWZ(tz0), pb);
        int maxPxX = (int) Math.floorDiv(live.tileMinWX(tx1), pb) + LiveTileStore.TILE_PIXELS;
        int maxPxZ = (int) Math.floorDiv(live.tileMinWZ(tz1), pb) + LiveTileStore.TILE_PIXELS;
        int cell = BIOME_LABEL_VIEW_CELL_PX;
        int centerX = (int) (Math.floorDiv((long) ((minPxX + maxPxX) / 2), cell) * cell + cell / 2);
        int centerZ = (int) (Math.floorDiv((long) ((minPxZ + maxPxZ) / 2), cell) * cell + cell / 2);
        int spanX = Math.max(LiveTileStore.TILE_PIXELS, maxPxX - minPxX);
        int spanZ = Math.max(LiveTileStore.TILE_PIXELS, maxPxZ - minPxZ);
        int halfW = Math.max(256, Math.min(2048, spanX / 2 + 256));
        int halfH = Math.max(256, Math.min(2048, spanZ / 2 + 256));
        // quantise the extents first: a one-tile change at the viewport edge must not rebuild
        halfW = (halfW + 255) & ~255;
        halfH = (halfH + 255) & ~255;
        // ... then shrink in 256 px steps until the region fits the label budget, so the guard in
        // ensureBiomeLabels() is never the thing that silently rejects the fallback (B2)
        while ((long) (halfW * 2) * (halfH * 2) > BIOME_LABEL_MAX_PIXELS
                && (halfW > 256 || halfH > 256)) {
            if (halfW >= halfH) {
                halfW = Math.max(256, halfW - 256);
            } else {
                halfH = Math.max(256, halfH - 256);
            }
        }
        ensureBiomeLabels(centerX, centerZ, halfW, halfH);
    }

    /**
     * True when a whole-store label snapshot fits the label budget. Evaluated before any
     * allocation and re-checked on every call so a store that shrinks (evictions, map scale
     * change) gets the full path back.
     */
    private static boolean biomeLabelsFullAllowed(LiveTileStore live) {
        if (!live.hasBounds()) return false;
        long tilesX = (long) live.maxTileX() - live.minTileX() + 1L;
        long tilesZ = (long) live.maxTileZ() - live.minTileZ() + 1L;
        if (tilesX <= 0L || tilesZ <= 0L) return false;
        long wpx = tilesX * LiveTileStore.TILE_PIXELS;
        long hpx = tilesZ * LiveTileStore.TILE_PIXELS;
        if (wpx > 16_384L || hpx > 16_384L) return false;
        return wpx * hpx <= BIOME_LABEL_MAX_PIXELS;
    }

    /**
     * Cheap "is the label layer actually drawn" gate (M4). The renderer draws labels only while
     * {@code zoom * guiScale >= 1}; the visible tile span covers at least the GUI width, so a very
     * wide span means the label layer is off. Skipping the build keeps a zoomed-out map from
     * paying for labels nobody sees (the full build is retried as soon as the span shrinks).
     */
    private boolean biomeLabelsLikelyVisible(LiveTileStore live) {
        // 3D gates its labels on a camera-derived zoom, and pumpFor3D's tile span is the terrain
        // pipeline radius rather than the screen footprint, so the 2D estimate below does not apply
        if (view3d) return true;
        if (!live.visibleTileBounds(biomeViewportBounds)) return false;
        long spanPx = (long) (biomeViewportBounds[2] - biomeViewportBounds[0] + 1)
                * LiveTileStore.TILE_PIXELS;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return true;
        int guiWidth = mc.getWindow().getGuiScaledWidth();
        if (guiWidth <= 0) return true;
        // tiles cover at least the GUI width, so this under-estimates the real zoom a little
        double zoomEstimate = guiWidth / (double) Math.max(1L, spanPx);
        // the renderer threshold is 1.0; only skip when clearly below it
        return zoomEstimate * mc.getWindow().getGuiScale() >= 0.75;
    }

    /**
     * Drops every derived label array. Labels are cheap compared to the pixel snapshots, but the
     * release paths should still leave no biome state behind after the map closes or the overlay
     * is switched off (M2).
     */
    private void clearBiomeLabels() {
        biomeLabelsFlat = new int[0];
        biomeLabelsSnapshot = null;
        biomeLabelsGlobalReady = false;
        biomeLabelsGlobalVersion = -1;
        biomeLabelsRegionReady = false;
        biomeLabelsRegionVersion = -1;
        nextBiomeFullAttemptMs = 0L;
        nextTileBiomeAttemptMs = 0L;
        lastBiomeLabelBuildMs = 0L;
    }

    /**
     * Optional hint from the map screen: when labels cannot be drawn at the current zoom the
     * screen may switch label building off entirely. Defaults to true, so callers that never set
     * it keep the previous behaviour.
     */
    public void setBiomeLabelsWanted(boolean wanted) {
        biomeLabelsWanted = wanted;
    }

    /**
     * Ensures the biome overlay texture for the current view.
     *
     * <p>The unified tile renderer is the only 2D path (see {@link #isTile2DMode()}), so this always
     * builds the view-region texture. The legacy full-map branch was unreachable and was removed in
     * 0.5.0 together with its per-open {@code NativeImage} + {@code DynamicTexture} registration; the
     * shared helpers ({@code buildBiomeImage/Edges/Labels}) stay because the tile path uses them.</p>
     */
    public void ensureBiomeTexture() {
        ensureTileBiomeTexture(0, 0, 2048, 2048);
    }

    public void ensureBiomeTexture(int centerPxX, int centerPzX, int halfW, int halfH) {
        ensureTileBiomeTexture(centerPxX, centerPzX, halfW, halfH);
    }

    /** Builds the biome border texture/labels from the loaded tiles, without a global snapshot. */
    private void ensureTileBiomeTexture(int centerPxX, int centerPzX, int halfW, int halfH) {
        long now = System.currentTimeMillis();
        boolean sameView = centerPxX == biomeViewCenterPxX && centerPzX == biomeViewCenterPzX
                && halfW == biomeViewHalfW && halfH == biomeViewHalfH;
        if (biomeTextureId != null && biomeEdgeVersion == BIOME_EDGE_VERSION && sameView) return;
        if (now < nextTileBiomeAttemptMs) return;
        LiveTileStore live = liveTiles;
        if (live == null) return;
        if (biomeTextureId != null && biomeEdgeVersion == BIOME_EDGE_VERSION && !sameView) {
            if (now - lastBiomeViewBuildMs < 500L) return;
            markTileBiomeStale();
        }
        if (!buildingBiome.compareAndSet(false, true)) return;
        lastBiomeViewBuildMs = now;
        final int epochAtStart = worldEpoch;
        final int generationAtStart = biomeBuildGeneration;
        final Map<Integer, String> names = tileBiomeNames;
        final int reqCenterX = centerPxX, reqCenterZ = centerPzX;
        final int reqHalfW = Math.max(32, Math.min(2048, halfW));
        final int reqHalfH = Math.max(32, Math.min(2048, halfH));
        loader.submit(() -> {
            NativeImage bimg = null;
            try {
                // Only snapshot the visible region; a full explored-map rectangle can be huge.
                Snapshot s = live.buildSnapshotRegion(reqCenterX, reqCenterZ, reqHalfW, reqHalfH, names);
                if (s == null) {
                    nextTileBiomeAttemptMs = System.currentTimeMillis() + 5_000L;
                    buildingBiome.set(false);
                    return;
                }
                bimg = buildBiomeImage(s);
                int[] labels = buildBiomeLabels(s);
                int offX = (int) Math.floorDiv(s.minWX, s.pixelBlocks);
                int offZ = (int) Math.floorDiv(s.minWZ, s.pixelBlocks);
                for (int i = 0; i + 2 < labels.length; i += 3) {
                    labels[i] += offX;
                    labels[i + 1] += offZ;
                }
                final NativeImage image = bimg;
                final int[] finalLabels = labels;
                final Snapshot snapshot = s;
                Minecraft.getInstance().execute(() -> {
                    try {
                        if (epochAtStart != worldEpoch || liveTiles != live
                                || generationAtStart != biomeBuildGeneration) {
                            if (image != null) image.close();
                            return;
                        }
                        biomeEdgeVersion = BIOME_EDGE_VERSION;
                        biomeLabelsFlat = finalLabels;
                        biomeLabelsSnapshot = snapshot;
                        biomeTextureMinWX = offX;
                        biomeTextureMinWZ = offZ;
                        biomeTextureWidth = snapshot.width;
                        biomeTextureHeight = snapshot.height;
                        biomeViewCenterPxX = reqCenterX;
                        biomeViewCenterPzX = reqCenterZ;
                        biomeViewHalfW = reqHalfW;
                        biomeViewHalfH = reqHalfH;
                        if (image != null) {
                            releaseOne(Minecraft.getInstance(), biomeTextureId);
                            biomeImage = image;
                            DynamicTexture btex = new DynamicTexture(() -> "voxymap_bimg", image);
                            Identifier bid = Identifier.fromNamespaceAndPath("voxymap", "map_biomes");
                            Minecraft.getInstance().getTextureManager().register(bid, btex);
                            biomeTextureId = bid;
                        }
                    } finally {
                        buildingBiome.set(false);
                    }
                });
            } catch (Throwable t) {
                if (bimg != null) bimg.close();
                nextTileBiomeAttemptMs = System.currentTimeMillis() + 5_000L;
                buildingBiome.set(false);
                t.printStackTrace();
            }
        });
    }

    public int getBiomeTextureMinWX() {
        return biomeTextureMinWX;
    }

    public int getBiomeTextureMinWZ() {
        return biomeTextureMinWZ;
    }

    public int getBiomeTextureWidth() {
        return biomeTextureWidth;
    }

    public int getBiomeTextureHeight() {
        return biomeTextureHeight;
    }

    private void uploadTexture(Snapshot s, int[] rgb) {
        ColorFrame prev = colorFrame;
        colorFrame = new ColorFrame(rgb, s.width, s.height, prev == null ? 1 : prev.epoch + 1);
        // The tile renderer is the only 2D consumer now; no global texture upload is needed.
        getLiveTiles();
        releaseOne(Minecraft.getInstance(), biomeTextureId);
        biomeTextureId = null;
        biomeImage = null;
        nextTileBiomeAttemptMs = 0L;
    }
    /**
     * Incremental colour update: patches only the given pixel rectangle into the live NativeImages
     * and uploads them on the main thread. The 1/4 texture is small enough to refresh fully.
     */
    

    /** Writes the 1/4 box-filtered version into an existing small image. */
    private static void writeSmall(NativeImage small, int[] rgb, int w, int h) {
        int sw = small.getWidth();
        int sh = small.getHeight();
        for (int z = 0; z < sh; z++) {
            for (int x = 0; x < sw; x++) {
                int r = 0, g = 0, b = 0, n = 0;
                for (int dz = 0; dz < 4; dz++) {
                    int zz = z * 4 + dz;
                    if (zz >= h) break;
                    for (int dx = 0; dx < 4; dx++) {
                        int xx = x * 4 + dx;
                        if (xx >= w) break;
                        int c = rgb[zz * w + xx];
                        r += (c >> 16) & 0xFF;
                        g += (c >> 8) & 0xFF;
                        b += c & 0xFF;
                        n++;
                    }
                }
                if (n == 0) n = 1;
                small.setPixelABGR(x, z, 0xFF000000 | ((b / n) << 16) | ((g / n) << 8) | (r / n));
            }
        }
    }

    private static NativeImage buildBiomeImage(Snapshot s) {
        int w = s.width, h = s.height;
        long[] pixels = s.pixels;
        int[] biomeArr = new int[w * h];
        for (int i = 0; i < w * h; i++) {
            if (pixels[i] != LONG_EMPTY) biomeArr[i] = (int) ((pixels[i] >>> 53) & 0x1FF);
        }
        NativeImage bimg = new NativeImage(w, h, false);
        for (int i = 0; i < w * h; i++) {
            bimg.setPixelABGR(i % w, i / w, 0);
        }
        // 1) border mask: pixels whose 4-neighbour belongs to another biome
        boolean[] edge = new boolean[w * h];
        for (int z = 0; z < h; z++) {
            for (int x = 0; x < w; x++) {
                int i2 = z * w + x;
                if (pixels[i2] == LONG_EMPTY) continue;
                edge[i2] = (x < w - 1 && pixels[i2 + 1] != LONG_EMPTY && biomeArr[i2] != biomeArr[i2 + 1])
                        || (z < h - 1 && pixels[i2 + w] != LONG_EMPTY && biomeArr[i2] != biomeArr[i2 + w]);
            }
        }
        // 2) keep every border pixel, but alternate full and 25% opacity in a 1px checkerboard:
        // the line stays continuous while the dashes still read at any zoom/direction.
        for (int z = 0; z < h; z++) {
            for (int x = 0; x < w; x++) {
                int i2 = z * w + x;
                if (!edge[i2]) continue;
                int alpha = ((x + z) & 1) == 0 ? 0xC0 : 0x40;
                bimg.setPixelABGR(x, z, (alpha << 24) | 0xCCFF00);
            }
        }
        return bimg;
    }

    /**
     * Biome id stored in a packed pixel column (bits 53..61). Callers must exclude
     * {@link #LONG_EMPTY} first: the empty sentinel has bit 63 set and would decode to 0.
     */
    private static int biomeOf(long packed) {
        return (int) ((packed >>> 53) & 0x1FF);
    }

    /**
     * Label anchors for a snapshot, as flat {@code {x, z, biomeId}} triples in snapshot pixels.
     *
     * <p>Peak memory (the reason this stays bounded): {@code visited} + {@code inRegion} are
     * 1 B/px, {@code dist} and {@code bq} are 4 B/px each, so 10 B/px here, plus the region-sized
     * queue in {@link #pickLabelPoint} (worst case another 4 B/px). The caller caps the snapshot at
     * {@link #BIOME_LABEL_MAX_PIXELS}, i.e. ~110 MB transient for one build at the cap, and nothing
     * is retained afterwards. The former {@code biomeArr} (another 4 B/px) was dropped: the biome
     * id is decoded from the packed pixel on demand instead.</p>
     */
    private static int[] buildBiomeLabels(Snapshot s) {
        return buildBiomeLabels(s, 0);
    }

    /**
     * @param minAreaPx threshold in <em>snapshot</em> pixels, or 0 to use the configured value
     *                  (which is expressed in map pixels, i.e. store {@code pixelBlocks} squares)
     */
    private static int[] buildBiomeLabels(Snapshot s, int minAreaPx) {
        int w = s.width, h = s.height;
        long[] pixels = s.pixels;
        int n = w * h;
        boolean[] visited = new boolean[n];
        boolean[] inRegion = new boolean[n];
        int[] dist = new int[n];
        int[] bq = new int[n];
        int[] labels = new int[3 * 128];
        int labelCount = 0;
        int minArea = minAreaPx > 0 ? minAreaPx : Math.max(1, VoxyMapConfig.BIOME_LABEL_MIN_AREA.get());
        for (int st = 0; st < n; st++) {
            if (visited[st] || pixels[st] == LONG_EMPTY) continue;
            int qh = 0, qt = 0;
            bq[qt++] = st;
            visited[st] = true;
            inRegion[st] = true;
            int b0 = biomeOf(pixels[st]);
            while (qh < qt) {
                int ii = bq[qh++];
                int x = ii % w, z = ii / w;
                if (x > 0) { int j = ii - 1; if (!visited[j] && pixels[j] != LONG_EMPTY && biomeOf(pixels[j]) == b0) { visited[j] = true; inRegion[j] = true; bq[qt++] = j; } }
                if (x < w - 1) { int j = ii + 1; if (!visited[j] && pixels[j] != LONG_EMPTY && biomeOf(pixels[j]) == b0) { visited[j] = true; inRegion[j] = true; bq[qt++] = j; } }
                if (z > 0) { int j = ii - w; if (!visited[j] && pixels[j] != LONG_EMPTY && biomeOf(pixels[j]) == b0) { visited[j] = true; inRegion[j] = true; bq[qt++] = j; } }
                if (z < h - 1) { int j = ii + w; if (!visited[j] && pixels[j] != LONG_EMPTY && biomeOf(pixels[j]) == b0) { visited[j] = true; inRegion[j] = true; bq[qt++] = j; } }
            }
            if (qt >= minArea) {
                int point = pickLabelPoint(bq, qt, inRegion, dist, w, h);
                if ((labelCount + 1) * 3 > labels.length) {
                    labels = Arrays.copyOf(labels, Math.max(labels.length * 2, (labelCount + 1) * 3));
                }
                labels[labelCount * 3] = point % w;
                labels[labelCount * 3 + 1] = point / w;
                labels[labelCount * 3 + 2] = b0;
                labelCount++;
            }
            // reset the per-region scratch so the next region starts blank
            for (int k = 0; k < qt; k++) {
                inRegion[bq[k]] = false;
                dist[bq[k]] = 0;
            }
        }
        return Arrays.copyOf(labels, labelCount * 3);
    }

    /**
     * The configured label min-area is in map pixels (one map pixel covers {@code storeBlocks}
     * blocks), but a coarse label snapshot pixel covers {@code snapshotBlocks} blocks. Comparing the
     * raw value against the coarse component size applied a stricter filter by the area ratio: with
     * an 8-block stride the 600 px default became 600 coarse pixels = 38,400 blocks^2, which dropped
     * biomes that are plainly large enough. Divide by the ratio so the visible threshold is the same
     * on both grids.
     */
    private static int scaledLabelMinArea(int snapshotBlocks, int storeBlocks) {
        int cfg = Math.max(1, VoxyMapConfig.BIOME_LABEL_MIN_AREA.get());
        int ratio = Math.max(1, snapshotBlocks / Math.max(1, storeBlocks));
        return (int) Math.max(1, cfg / ((long) ratio * ratio));
    }

    /**
     * Label anchor inside the region: the pixel farthest from the region border (centre of the
     * largest inscribed circle). Keeps labels inside concave shapes where a plain centroid can fall
     * outside the biome.
     */
    private static int pickLabelPoint(int[] region, int count, boolean[] inRegion, int[] dist, int w, int h) {
        int[] queue = new int[count];
        int qh = 0, qt = 0;
        for (int k = 0; k < count; k++) {
            int p = region[k];
            int x = p % w, z = p / w;
            boolean border = x == 0 || z == 0 || x == w - 1 || z == h - 1
                    || !inRegion[p - 1] || !inRegion[p + 1] || !inRegion[p - w] || !inRegion[p + w];
            if (border) {
                dist[p] = 1;
                queue[qt++] = p;
            } else {
                dist[p] = Integer.MAX_VALUE;
            }
        }
        while (qh < qt) {
            int p = queue[qh++];
            int nd = dist[p] + 1;
            int x = p % w, z = p / w;
            if (x > 0 && inRegion[p - 1] && dist[p - 1] == Integer.MAX_VALUE) { dist[p - 1] = nd; queue[qt++] = p - 1; }
            if (x < w - 1 && inRegion[p + 1] && dist[p + 1] == Integer.MAX_VALUE) { dist[p + 1] = nd; queue[qt++] = p + 1; }
            if (z > 0 && inRegion[p - w] && dist[p - w] == Integer.MAX_VALUE) { dist[p - w] = nd; queue[qt++] = p - w; }
            if (z < h - 1 && inRegion[p + w] && dist[p + w] == Integer.MAX_VALUE) { dist[p + w] = nd; queue[qt++] = p + w; }
        }
        int best = region[0], bestD = -1;
        for (int k = 0; k < count; k++) {
            int p = region[k];
            if (dist[p] > bestD) {
                bestD = dist[p];
                best = p;
            }
        }
        return best;
    }

    @FunctionalInterface
    private interface BandTask {
        void run(int z0, int z1);
    }

    /** Runs a row band task on up to 8 daemon threads; falls back to inline for tiny heights. */
    private static void parallelRows(int h, BandTask task) {
        // Colour-pool workers already provide parallelism across tiles. Spawning another 8 threads
        // for every 272px tile analysis caused a thread storm and made colour jobs slower.
        if (tileColorState.get() != null) {
            task.run(0, h);
            return;
        }
        int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
        if (threads <= 1 || h < 64) {
            task.run(0, h);
            return;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(threads);
        for (int k = 0; k < threads; k++) {
            final int z0 = k * h / threads;
            final int z1 = (k + 1) * h / threads;
            Thread th = new Thread(() -> {
                try {
                    task.run(z0, z1);
                } finally {
                    latch.countDown();
                }
            }, "voxymap-color-" + k);
            th.setDaemon(true);
            th.start();
        }
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private int[] renderColor(Snapshot s, String style, int sea) {
        return renderColor(s, style, sea, true);
    }

    /**
     * @param rebuildLabels rebuild the biome label array. Style switches and 3D colour re-renders
     *                      leave the biomes untouched, so they can reuse the previous labels.
     */

    /**
     * Contour mask from the smoothed land height, dropping small fragments by connected-area size.
     * Depends only on the terrain + contour settings, never on the colour theme.
     */
    /** reusable buffers for computeContour (full and incremental analysis both run on the loader) */

    private static final class ContourScratch {
        boolean[] raw;
        boolean[] seen;
        int[] stack;
    }

    /** Per-thread contour scratch; the previous shared buffers raced between colour workers. */
    private static final ThreadLocal<ContourScratch> CONTOUR_SCRATCH =
            ThreadLocal.withInitial(ContourScratch::new);

    private boolean[] computeContour(int[] topArr, boolean[] isWaterPix,
                                     int lo, int hi, int w, int h, boolean enabled, int[] stackBuf) {
        boolean[] contour = new boolean[w * h];
        if (!enabled) return contour;
        int contourInterval = Math.max(10, (hi - lo) / Math.max(1, VoxyMapConfig.CONTOUR_DENSITY.get()));
        int minContourArea = VoxyMapConfig.MIN_CONTOUR_AREA.get();
        int cells = w * h;
        ContourScratch scratch = CONTOUR_SCRATCH.get();
        boolean[] contourRaw = scratch.raw;
        if (contourRaw == null || contourRaw.length != cells) contourRaw = scratch.raw = new boolean[cells];
        else Arrays.fill(contourRaw, false);
        final int[] fTopA = topArr;
        final boolean[] fWaterC = isWaterPix;
        final boolean[] fRaw = contourRaw;
        final int fwC = w;
        final int fhC = h;
        final int fInterval = contourInterval;
        parallelRows(fhC, (z0, z1) -> {
            for (int z = z0; z < z1; z++) {
                int rowBase = z * fwC;
                for (int x = 0; x < fwC; x++) {
                    int i = rowBase + x;
                    if (fTopA[i] == Integer.MIN_VALUE || fWaterC[i]) continue;
                    // raw (unsmoothed) heights: contours follow the actual terrain, not an
                    // averaged height field (the same data the shading now uses)
                    int tv = fTopA[i];
                    if (tv == Integer.MIN_VALUE) continue;
                    if (x < fwC - 1 && fTopA[i + 1] != Integer.MIN_VALUE
                            && Math.floorDiv(tv, fInterval) != Math.floorDiv(fTopA[i + 1], fInterval)) {
                        fRaw[i] = true;
                    } else if (z < fhC - 1 && fTopA[i + fwC] != Integer.MIN_VALUE
                            && Math.floorDiv(tv, fInterval) != Math.floorDiv(fTopA[i + fwC], fInterval)) {
                        fRaw[i] = true;
                    }
                }
            }
        });
        boolean[] seen = scratch.seen;
        if (seen == null || seen.length != cells) seen = scratch.seen = new boolean[cells];
        else Arrays.fill(seen, false);
        int[] stack = (scratch.stack != null && scratch.stack.length >= cells) ? scratch.stack
                : (scratch.stack = new int[cells]);
        for (int start = 0; start < w * h; start++) {
            if (!contourRaw[start] || seen[start]) continue;
            int qh = 0, qt = 0;
            boolean touchesEdge = false;
            stack[qt++] = start;
            seen[start] = true;
            while (qh < qt) {
                int idx = stack[qh++];
                int x = idx % w, z = idx / w;
                if (x == 0 || z == 0 || x == w - 1 || z == h - 1) touchesEdge = true;
                for (int dz = -1; dz <= 1; dz++) {
                    int zz = z + dz;
                    if (zz < 0 || zz >= h) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        int xx = x + dx;
                        if (xx < 0 || xx >= w) continue;
                        int j = zz * w + xx;
                        if (contourRaw[j] && !seen[j]) {
                            seen[j] = true;
                            stack[qt++] = j;
                        }
                    }
                }
            }
            // A component that reaches the window edge is truncated by the window, not noise. The tile
            // pass uses a 272x272 window (256 + an 8px neighbour halo), so a contour line crossing a
            // tile border is cut there; dropping such a component by area made the line stop dead at
            // the border (measured on real tiles: 10% of the border contour pixels were lost, and the
            // same line then reappeared in the neighbouring tile only if its half was long enough).
            if (touchesEdge || qt >= minContourArea) {
                for (int k = 0; k < qt; k++) contour[stack[k]] = true;
            }
        }
        return contour;
    }

    private int[] renderColor(Snapshot s, String style, int sea, boolean rebuildLabels) {
        TerrainCache tc = terrainFor(s, sea);
        boolean wantContour = effectiveContours();
        if (tc.contourEnabled != wantContour) {
            // contour visibility is a separate switch: rebuild only the mask, keep the terrain cache
            tc.contour = computeContour(tc.topArr, tc.isWaterPix, tc.lo, tc.hi,
                    tc.width, tc.height, wantContour, null);
            tc.contourEnabled = wantContour;
        }
        int[] rgb = colorize(tc, style);
        if (rebuildLabels && !skipBiomeLabels) {
            biomeLabelsFlat = buildBiomeLabels(s);
            biomeLabelsSnapshot = s;
        }
        progress = 95;
        return rgb;
    }

    /** Cached, style-independent terrain analysis shared by every colour theme. */
    private static final class TerrainCache {
        final Snapshot snapshot;
        final int sea;
        final String fingerprint;
        final int[] topArr;
        final boolean[] isWaterPix;
        boolean[] contour;
        boolean contourEnabled;
        final float[] depthMap;
        final int lo;
        final int hi;
        int rampLo;
        int rampHi;
        final boolean adaptive;
        final int width;
        final int height;
        final int pixelBlocks;

        TerrainCache(Snapshot snapshot, int sea, String fingerprint, int[] topArr,
                     boolean[] isWaterPix, boolean[] contour,
                     float[] depthMap, int lo, int hi, int rampLo, int rampHi,
                     boolean adaptive, int width, int height, int pixelBlocks) {
            this.snapshot = snapshot;
            this.sea = sea;
            this.fingerprint = fingerprint;
            this.topArr = topArr;
            this.isWaterPix = isWaterPix;
            this.contour = contour;
            this.depthMap = depthMap;
            this.lo = lo;
            this.hi = hi;
            this.rampLo = rampLo;
            this.rampHi = rampHi;
            this.adaptive = adaptive;
            this.width = width;
            this.height = height;
            this.pixelBlocks = pixelBlocks;
        }
    }

    private volatile TerrainCache terrainCache;

    /** Per-colour-worker terrain/ramp state; the shared field is only for global refreshes. */
    private static final class TileColorState {
        TerrainCache cache;
        int lo, hi, rampLo, rampHi;
    }

    private static final ThreadLocal<TileColorState> tileColorState = new ThreadLocal<>();
    /** Tile colour jobs are never part of the cancellable global refresh. */
    private static final ThreadLocal<Long> tileRenderToken = new ThreadLocal<>();

    /** Ramp limits shared by every tile so adaptive/min-max ramps cannot shift per tile. */
    private volatile Snapshot globalRampSnap;    private volatile String globalRampFingerprint;
    private volatile int globalLo = FALLBACK_SEA, globalHi = FALLBACK_SEA + 820;
    private volatile int globalRampLo = FALLBACK_SEA, globalRampHi = FALLBACK_SEA + 820;
    private boolean useRampOverride;
    private int overrideLo, overrideHi, overrideRampLo, overrideRampHi;
    /** per-thread one-entry tile lookup cache used by 3D/hover queries */
    private static final ThreadLocal<Object[]> LIVE_QUERY_CACHE =
            ThreadLocal.withInitial(() -> new Object[]{Long.MIN_VALUE, null});

    /**
     * Settings that change the rendered 2D colours. The config screen compares this before/after
     * applying the draft and only schedules a full 2D recolour when something in this set changed;
     * 3D-only settings (AO, FOV, distances, advanced/voxel toggles) no longer trigger the expensive
     * terrain re-analysis + recolour.
     */
    public static String colorSettingsSignature() {
        return VoxyMapConfig.DRAW_HILLSHADE.get() + "|"
                + VoxyMapConfig.LIGHT_STRENGTH.get() + "|" + VoxyMapConfig.LIGHT_AMBIENT.get() + "|"
                + VoxyMapConfig.CONTOUR_DENSITY.get() + "|"
                + VoxyMapConfig.IGNORE_PLANT_HEIGHT.get() + "|"
                + VoxyMapConfig.MIN_CONTOUR_AREA.get() + "|"
                + VoxyMapConfig.WATER_BLUR.get() + "|" + VoxyMapConfig.WATER_BLUR_RADIUS.get() + "|"
                + VoxyMapConfig.WATER_BLUR_PASSES.get() + "|" + VoxyMapConfig.DRAW_WATER_DEPTH.get() + "|"
                + VoxyMapConfig.FILL_HOLES.get() + "|" + VoxyMapConfig.DENOISE.get() + "|"
                + VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get() + "|" + VoxyMapConfig.MIN_MAX_RAMP.get() + "|"
                + VoxyMapConfig.BIOME_COLORS.get() + "|" + VoxyMapConfig.SHOW_BIOMES.get() + "|"
                + VoxyMapConfig.IGNORE_PLANT_HEIGHT.get() + "|"
                + VoxyMapConfig.DEBUG_MISSING_BLOCKS.get();
    }
    /** Settings that shape the terrain analysis; changing any of them invalidates the cache. */
    private static String terrainFingerprint() {
        return VoxyMapConfig.FILL_HOLES.get() + "|" + VoxyMapConfig.DENOISE.get() + "|"
                + VoxyMapConfig.IGNORE_PLANT_HEIGHT.get() + "|"
                + VoxyMapConfig.WATER_BLUR.get() + "|" + VoxyMapConfig.WATER_BLUR_RADIUS.get() + "|"
                + VoxyMapConfig.WATER_BLUR_PASSES.get() + "|" + VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get() + "|"
                + VoxyMapConfig.MIN_MAX_RAMP.get() + "|" + VoxyMapConfig.CONTOUR_DENSITY.get() + "|"
                + VoxyMapConfig.MIN_CONTOUR_AREA.get();
    }

    private TerrainCache terrainFor(Snapshot s, int sea) {
        String fp = terrainFingerprint();
        TileColorState colorState = tileColorState.get();
        TerrainCache cached = colorState != null ? colorState.cache : terrainCache;
        if (cached != null && cached.snapshot == s && cached.sea == sea && fp.equals(cached.fingerprint)) {
            return cached;
        }
        // Drop the stale cache before allocating the new analysis arrays. It pins the previous
        // snapshot plus ~22 B/px of arrays; on an 87M-pixel refresh that is ~2.6 GB of avoidable
        // peak and was what pushed the colour pass into OutOfMemoryError.
        if (colorState != null) colorState.cache = null; else terrainCache = null;
        long[] pixels = s.pixels;
        int w = s.width;
        int h = s.height;
        int pixelBlocks = s.pixelBlocks;

        // one shared BFS/scratch buffer reused by the sequential passes below
        int[] scratch = new int[w * h];
        int[] topArr = new int[pixels.length];
        int[] floorArr = new int[pixels.length];
        boolean[] isWaterPix = new boolean[pixels.length];
        {
            final long[] fPixels = pixels;
            final int[] fTop = topArr;
            final int[] fFloor = floorArr;
            final boolean[] fWater = isWaterPix;
            parallelRows(h, (z0, z1) -> {
                for (int z = z0; z < z1; z++) {
                    int rowBase = z * w;
                    for (int x = 0; x < w; x++) {
                        int i = rowBase + x;
                        if (fPixels[i] == LONG_EMPTY) {
                            fTop[i] = Integer.MIN_VALUE;
                            fFloor[i] = Integer.MIN_VALUE;
                        } else {
                            int tv = (int) ((fPixels[i] >>> 24) & 0xFFFF) - 32768;
                            int fl = (int) (fPixels[i] & 0xFFFF) - 32768;
                            boolean tw = (fPixels[i] & (1L << 52)) != 0;
                            if (tv == NO_TOP) {
                                tv = fl != NO_SOLID ? fl : Integer.MIN_VALUE;
                                tw = false;
                            } else {
                                tv = SurfaceClassTable.INSTANCE.adjustedTop(fPixels[i], tv);
                            }
                            fTop[i] = tv;
                            fWater[i] = tw;
                            fFloor[i] = tv == Integer.MIN_VALUE ? Integer.MIN_VALUE
                                    : ((tw && fl != NO_SOLID && fl < tv) ? fl : tv);
                        }
                    }
                }
            });
        }

        progress = 83;

        // fill interior data holes: connected empty regions that do not touch the map border
        // (and are small enough) get values spread inwards from the surrounding terrain
        if (VoxyMapConfig.FILL_HOLES.get()) {
            final int maxHoleArea = 500;
            boolean[] visited = new boolean[w * h];
            int[] queue = scratch;
            for (int sIdx = 0; sIdx < w * h; sIdx++) {
                if (visited[sIdx] || topArr[sIdx] != Integer.MIN_VALUE) continue;
                int qh = 0, qt = 0;
                queue[qt++] = sIdx;
                visited[sIdx] = true;
                boolean touchesBorder = false;
                while (qh < qt) {
                    int idx = queue[qh++];
                    int x = idx % w;
                    int z = idx / w;
                    if (x == 0 || x == w - 1 || z == 0 || z == h - 1) touchesBorder = true;
                    for (int dz = -1; dz <= 1; dz++) {
                        int zz = z + dz;
                        if (zz < 0 || zz >= h) continue;
                        for (int dx = -1; dx <= 1; dx++) {
                            int xx = x + dx;
                            if (xx < 0 || xx >= w) continue;
                            int j = zz * w + xx;
                            if (topArr[j] == Integer.MIN_VALUE && !visited[j]) {
                                visited[j] = true;
                                queue[qt++] = j;
                            }
                        }
                    }
                }
                if (qt > maxHoleArea) continue; // large empty region = unexplored
                if (touchesBorder && qt > 200) continue; // medium region touching the rim = map edge
                boolean any = true;
                while (any) {
                    any = false;
                    int[] toFill = new int[qt];
                    int[] vals = new int[qt];
                    int n = 0;
                    for (int t = 0; t < qt; t++) {
                        int idx = queue[t];
                        if (topArr[idx] != Integer.MIN_VALUE) continue;
                        int x = idx % w, z = idx / w;
                        int sum = 0, cnt = 0;
                        for (int dz = -1; dz <= 1; dz++) {
                            int zz = z + dz;
                            if (zz < 0 || zz >= h) continue;
                            for (int dx = -1; dx <= 1; dx++) {
                                int xx = x + dx;
                                if (xx < 0 || xx >= w) continue;
                                int v = topArr[zz * w + xx];
                                if (v != Integer.MIN_VALUE) {
                                    sum += v;
                                    cnt++;
                                }
                            }
                        }
                        if (cnt > 0) {
                            toFill[n] = idx;
                            vals[n] = sum / cnt;
                            n++;
                        }
                    }
                    if (n == 0) break;
                    for (int t = 0; t < n; t++) {
                        topArr[toFill[t]] = vals[t];
                        isWaterPix[toFill[t]] = false;
                        floorArr[toFill[t]] = vals[t];
                    }
                    any = true;
                }
            }
        }

        progress = 85;

        // denoise isolated land-height outliers produced by LOD merging
        if (VoxyMapConfig.DENOISE.get()) {
            int[] den = topArr.clone();
            final int[] fTop = topArr;
            final boolean[] fWater = isWaterPix;
            final int fw = w;
            final int fh = h;
            parallelRows(h - 2, (z0, z1) -> {
                int[] vals = new int[9];
                int[] sorted = new int[9];
                for (int z = 1 + z0; z < 1 + z1 && z < fh - 1; z++) {
                    for (int x = 1; x < fw - 1; x++) {
                        int idx = z * fw + x;
                        if (fWater[idx] || fTop[idx] == Integer.MIN_VALUE) continue;
                        int n = 0;
                        for (int dz = -1; dz <= 1; dz++) {
                            for (int dx = -1; dx <= 1; dx++) {
                                int j = idx + dz * fw + dx;
                                if (!fWater[j] && fTop[j] != Integer.MIN_VALUE) vals[n++] = fTop[j];
                            }
                        }
                        if (n >= 5) {
                            System.arraycopy(vals, 0, sorted, 0, n);
                            Arrays.sort(sorted, 0, n);
                            int medv = sorted[n / 2];
                            if (Math.abs(fTop[idx] - medv) > 20) den[idx] = medv;
                        }
                    }
                }
            });
            topArr = den;
        }

        progress = 87;
        progress = 89;

        // water depth: real where known; missing columns fall back to a deep percentile,
        // coastal water stays shallow (the map rim is left empty)
        float[] depthMap = new float[w * h];
        boolean[] depthKnown = new boolean[w * h];
        // 90th percentile via a small histogram instead of a float[w*h] array (that array alone was
        // ~350 MB of peak heap on an 87M-pixel map)
        final int DEPTH_BINS = 4096;
        int[] depthHist = new int[DEPTH_BINS];
        int knownN = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (!isWaterPix[i] || topArr[i] == Integer.MIN_VALUE) continue;
            int floor = floorArr[i];
            if (floor < topArr[i]) {
                int d = topArr[i] - floor;
                depthMap[i] = d;
                depthKnown[i] = true;
                depthHist[Math.min(DEPTH_BINS - 1, d)]++;
                knownN++;
            }
        }
        float fillDepth = 20f;
        if (knownN > 0) {
            int target = (int) (knownN * 0.9f);
            int acc = 0;
            for (int b = 0; b < DEPTH_BINS; b++) {
                acc += depthHist[b];
                if (acc > target) {
                    fillDepth = Math.max(1f, b);
                    break;
                }
            }
        }
        final int coastalK = 6;
        boolean[] coastalBand = new boolean[w * h];
        // the smoothing scratch buffer is free again: reuse it for the coastal BFS queue instead of
        // allocating another int[w*h] (that is ~350 MB on this 87M-pixel map)
        int[] q = scratch;
        int qn = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (topArr[i] == Integer.MIN_VALUE) continue;
            if (!isWaterPix[i]) {
                coastalBand[i] = true;
                q[qn++] = i;
            }
        }
        int[] next = new int[w * h];
        for (int layer = 0; layer < coastalK && qn > 0; layer++) {
            int nn = 0;
            for (int t = 0; t < qn; t++) {
                int idx = q[t];
                int x = idx % w, z = idx / w;
                for (int dz = -1; dz <= 1; dz++) {
                    int zz = z + dz;
                    if (zz < 0 || zz >= h) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        int xx = x + dx;
                        if (xx < 0 || xx >= w) continue;
                        int j = zz * w + xx;
                        if (!coastalBand[j] && isWaterPix[j]) {
                            coastalBand[j] = true;
                            next[nn++] = j;
                        }
                    }
                }
            }
            int[] tmp = q;
            q = next;
            next = tmp;
            qn = nn;
        }
        for (int i = 0; i < pixels.length; i++) {
            if (isWaterPix[i] && !depthKnown[i] && topArr[i] != Integer.MIN_VALUE) {
                depthMap[i] = coastalBand[i] ? 2f : fillDepth;
                depthKnown[i] = true;
            }
        }

        progress = 91;

        // 3-pass separable box blur (sliding window) of the water depth only
        if (VoxyMapConfig.WATER_BLUR.get() && knownN > 0) {
            final int R = Math.max(1, VoxyMapConfig.WATER_BLUR_RADIUS.get());
            final int passes = Math.max(1, VoxyMapConfig.WATER_BLUR_PASSES.get());
            float[] cur = depthMap;
            float[] hbuf = new float[w * h];
            float[] vbuf = new float[w * h];
            final boolean[] fWaterB = isWaterPix;
            final int fw = w;
            final int fh = h;
            final int fR = R;
            for (int pass = 0; pass < passes; pass++) {
                final float[] fCur = cur;
                final float[] fHbuf = hbuf;
                final float[] fVbuf = vbuf;
                // horizontal pass: every row is independent
                parallelRows(fh, (z0, z1) -> {
                    for (int z = z0; z < z1; z++) {
                        int row = z * fw;
                        float sum = 0;
                        int cnt = 0;
                        for (int x = 0; x < fw && x <= fR; x++) {
                            if (fWaterB[row + x]) {
                                sum += fCur[row + x];
                                cnt++;
                            }
                        }
                        int c = cnt;
                        float su = sum;
                        for (int x = 0; x < fw; x++) {
                            int idx = row + x;
                            fHbuf[idx] = fWaterB[idx] && c > 0 ? su / c : fCur[idx];
                            int add = x + fR + 1;
                            int rem = x - fR;
                            if (add < fw && fWaterB[row + add]) {
                                su += fCur[row + add];
                                c++;
                            }
                            if (rem >= 0 && fWaterB[row + rem]) {
                                su -= fCur[row + rem];
                                c--;
                            }
                        }
                    }
                });
                // vertical pass: every column is independent -> split by column bands
                int colThreads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
                java.util.concurrent.CountDownLatch vLatch = new java.util.concurrent.CountDownLatch(
                        fw < 64 ? 1 : colThreads);
                int bands = fw < 64 ? 1 : colThreads;
                for (int band = 0; band < bands; band++) {
                    final int x0 = band * fw / bands;
                    final int x1 = (band + 1) * fw / bands;
                    Thread th = new Thread(() -> {
                        try {
                            for (int x = x0; x < x1; x++) {
                                float sum = 0;
                                int cnt = 0;
                                for (int z = 0; z < fh && z <= fR; z++) {
                                    int idx = z * fw + x;
                                    if (fWaterB[idx]) {
                                        sum += fHbuf[idx];
                                        cnt++;
                                    }
                                }
                                int c = cnt;
                                float su = sum;
                                for (int z = 0; z < fh; z++) {
                                    int idx = z * fw + x;
                                    fVbuf[idx] = fWaterB[idx] && c > 0 ? su / c : fHbuf[idx];
                                    int add = z + fR + 1;
                                    int rem = z - fR;
                                    if (add < fh && fWaterB[add * fw + x]) {
                                        su += fHbuf[add * fw + x];
                                        c++;
                                    }
                                    if (rem >= 0 && fWaterB[rem * fw + x]) {
                                        su -= fHbuf[rem * fw + x];
                                        c--;
                                    }
                                }
                            }
                        } finally {
                            vLatch.countDown();
                        }
                    }, "voxymap-blur-" + band);
                    th.setDaemon(true);
                    th.start();
                }
                try {
                    vLatch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                float[] tmp2 = cur;
                cur = vbuf;
                vbuf = tmp2;
            }
            depthMap = cur;
        }

        progress = 92;

        // adaptive colour ramp: stretch the land ramp to this world's actual height range.
        // Tile colour jobs override these with the world-wide parameters, otherwise every tile
        // would normalise its own local min/max and neighbouring tiles would use different ramps.
        boolean adaptive = VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get();
        int lo = sea, hi = worldMaxY(sea + 820);
        int rampLo = lo, rampHi = hi;
        if (colorState != null) {
            lo = colorState.lo;
            hi = colorState.hi;
            rampLo = colorState.rampLo;
            rampHi = colorState.rampHi;
        } else if (useRampOverride) {
            lo = overrideLo;
            hi = overrideHi;
            rampLo = overrideRampLo;
            rampHi = overrideRampHi;
        } else {
            if (adaptive) {
                // histogram of land heights: O(n) instead of sorting 70M+ values. The bin range covers
                // the real min/max heights (not a fixed [-64, 512] window) so heavily modded or
                // amplified terrain above y=512 keeps its ramp detail instead of saturating.
                int minH = Integer.MAX_VALUE, maxH = Integer.MIN_VALUE;
                int n = 0;
                for (int i = 0; i < w * h; i++) {
                    if (topArr[i] != Integer.MIN_VALUE && !isWaterPix[i]) {
                        if (topArr[i] < minH) minH = topArr[i];
                        if (topArr[i] > maxH) maxH = topArr[i];
                        n++;
                    }
                }
                if (n > 100 && maxH >= minH) {
                    int bin = Math.max(1, (maxH - minH) / 1024 + 1);
                    int bins = (maxH - minH) / bin + 1;
                    int[] hist = new int[bins];
                    for (int i = 0; i < w * h; i++) {
                        if (topArr[i] != Integer.MIN_VALUE && !isWaterPix[i]) {
                            hist[(topArr[i] - minH) / bin]++;
                        }
                    }
                    int lowIdx = (int) (n * 0.01f);
                    int highIdx = Math.min(n - 1, (int) (n * 0.99f));
                    int acc = 0;
                    int loH = minH;
                    int hiH = maxH;
                    boolean gotLo = false;
                    for (int k = 0; k < bins; k++) {
                        acc += hist[k];
                        if (!gotLo && acc > lowIdx) {
                            loH = minH + k * bin;
                            gotLo = true;
                        }
                        if (acc > highIdx) {
                            hiH = minH + k * bin;
                            break;
                        }
                    }
                    lo = loH;
                    hi = hiH;
                    if (hi - lo < 40) hi = lo + 40;
                }
            }

            // optional: land ramp from sea level up to the map's highest point (green -> white);
            // water already spans shallow -> deepest blue by depth, so its deepest point is the lowest floor
            rampLo = lo;
            rampHi = hi;
            if (VoxyMapConfig.MIN_MAX_RAMP.get()) {
                int maxH = Integer.MIN_VALUE;
                for (int i = 0; i < w * h; i++) {
                    int top = topArr[i];
                    if (top == Integer.MIN_VALUE || isWaterPix[i]) continue;
                    if (top > maxH) maxH = top;
                }
                if (maxH != Integer.MIN_VALUE && maxH - sea >= 40) {
                    rampLo = sea;
                    rampHi = maxH;
                }
            }
            globalLo = lo;
            globalHi = hi;
            globalRampLo = rampLo;
            globalRampHi = rampHi;
            globalRampSnap = s;
            globalRampFingerprint = fp;
        }
        // contour mask from the smoothed land height, then drop small fragments by connected-area size
        int contourInterval = Math.max(10, (hi - lo) / Math.max(1, VoxyMapConfig.CONTOUR_DENSITY.get()));
        boolean drawContours = effectiveContours();
        boolean[] contour = computeContour(topArr, isWaterPix, lo, hi, w, h, drawContours, next);

        TerrainCache built = new TerrainCache(s, sea, fp, topArr,
                isWaterPix, contour, depthMap, lo, hi, rampLo, rampHi,
                adaptive || VoxyMapConfig.MIN_MAX_RAMP.get(), w, h, pixelBlocks);
        built.contourEnabled = drawContours;
        if (colorState != null) colorState.cache = built; else terrainCache = built;
        return built;
    }

    // ------------------------------------------------- incremental colour patch (M3)

    /** Raw surface height of a packed column, matching the analysis initialization in terrainFor. */
    private static int rawTop(long packed) {
        if (packed == LONG_EMPTY) return Integer.MIN_VALUE;
        int tv = (int) ((packed >>> 24) & 0xFFFF) - 32768;
        if (tv == NO_TOP) {
            int fl = (int) (packed & 0xFFFF) - 32768;
            return fl != NO_SOLID ? fl : Integer.MIN_VALUE;
        }
        return SurfaceClassTable.INSTANCE.adjustedTop(packed, tv);
    }

    private static boolean rawWater(long packed) {
        if (packed == LONG_EMPTY) return false;
        if ((int) ((packed >>> 24) & 0xFFFF) - 32768 == NO_TOP) return false;
        return (packed & (1L << 52)) != 0;
    }

    /** Raw floor height used by the smoothing pass (land = top, water = sea floor). */
    private static int rawFloor(long packed) {
        if (packed == LONG_EMPTY) return Integer.MIN_VALUE;
        int tv = (int) ((packed >>> 24) & 0xFFFF) - 32768;
        int fl = (int) (packed & 0xFFFF) - 32768;
        boolean tw = (packed & (1L << 52)) != 0;
        if (tv == NO_TOP) tv = fl != NO_SOLID ? fl : Integer.MIN_VALUE;
        if (tv == Integer.MIN_VALUE) return Integer.MIN_VALUE;
        return (tw && fl != NO_SOLID && fl < tv) ? fl : tv;
    }

    /** Adaptive colour-ramp limits; mirrors the block in terrainFor. */
    /** Maximum build Y of the current dimension, or a fallback when no level is present. */
    private static int worldMaxY(int fallback) {
        var level = Minecraft.getInstance().level;
        return level != null ? Math.max(fallback, level.getMaxY()) : fallback;
    }

    private static int[] rampParams(int[] topArr, boolean[] isWaterPix, int sea, int w, int h) {
        int lo = sea, hi = worldMaxY(sea + 820);
        if (VoxyMapConfig.ADAPTIVE_COLOR_RAMP.get()) {
            int minH = Integer.MAX_VALUE, maxH = Integer.MIN_VALUE, n = 0;
            for (int i = 0; i < w * h; i++) {
                if (topArr[i] != Integer.MIN_VALUE && !isWaterPix[i]) {
                    if (topArr[i] < minH) minH = topArr[i];
                    if (topArr[i] > maxH) maxH = topArr[i];
                    n++;
                }
            }
            if (n > 100 && maxH >= minH) {
                int bin = Math.max(1, (maxH - minH) / 1024 + 1);
                int bins = (maxH - minH) / bin + 1;
                int[] hist = new int[bins];
                for (int i = 0; i < w * h; i++) {
                    if (topArr[i] != Integer.MIN_VALUE && !isWaterPix[i]) {
                        hist[(topArr[i] - minH) / bin]++;
                    }
                }
                int lowIdx = (int) (n * 0.01f);
                int highIdx = Math.min(n - 1, (int) (n * 0.99f));
                int acc = 0, loH = minH, hiH = maxH;
                boolean gotLo = false;
                for (int k = 0; k < bins; k++) {
                    acc += hist[k];
                    if (!gotLo && acc > lowIdx) {
                        loH = minH + k * bin;
                        gotLo = true;
                    }
                    if (acc > highIdx) {
                        hiH = minH + k * bin;
                        break;
                    }
                }
                lo = loH;
                hi = hiH;
                if (hi - lo < 40) hi = lo + 40;
            }
        }
        int rampLo = lo, rampHi = hi;
        if (VoxyMapConfig.MIN_MAX_RAMP.get()) {
            int maxH = Integer.MIN_VALUE;
            for (int i = 0; i < w * h; i++) {
                int top = topArr[i];
                if (top == Integer.MIN_VALUE || isWaterPix[i]) continue;
                if (top > maxH) maxH = top;
            }
            if (maxH != Integer.MIN_VALUE && maxH - sea >= 40) {
                rampLo = sea;
                rampHi = maxH;
            }
        }
        return new int[]{lo, hi, rampLo, rampHi};
    }

    /** Patched colour buffer + the rectangle it covers. */
    private static final class ColorPatch {
        final int[] rgb;
        final int x0, z0, x1, z1;
        final int contourDiff;

        ColorPatch(int[] rgb, int x0, int z0, int x1, int z1, int contourDiff) {
            this.rgb = rgb;
            this.x0 = x0;
            this.z0 = z0;
            this.x1 = x1;
            this.z1 = z1;
            this.contourDiff = contourDiff;
        }
    }

    /**
     * Updates only the analysed arrays / colours covered by the changed sections. Returns null when
     * the cheap path cannot guarantee the same result as a full analysis (water, fillHoles/denoise,
     * ramp change, style change, huge dirty area); the caller then runs the normal full render.
     */
    private ColorPatch incrementalColorPatch(Snapshot built, Snapshot prevSnap, TerrainCache tc, String style,
                                             int sea, int dx0, int dz0, int dx1, int dz1, RefreshReport report) {
        if (tc == null || tc.snapshot != prevSnap || tc.width != built.width || tc.height != built.height) {
            report.colorFallback = "no cached terrain analysis";
            return null;
        }
        if (!terrainFingerprint().equals(tc.fingerprint)) {
            report.colorFallback = "terrain settings changed";
            return null;
        }
        if (VoxyMapConfig.FILL_HOLES.get() || VoxyMapConfig.DENOISE.get()) {
            report.colorFallback = VoxyMapConfig.FILL_HOLES.get() ? "fillHoles enabled" : "denoise enabled";
            return null;
        }
        if (!style.equals(lastRenderedStyle)) {
            report.colorFallback = "style changed";
            return null;
        }
        ColorFrame cf = colorFrame;
        if (cf == null || cf.width != built.width || cf.height != built.height) {
            report.colorFallback = "no colour buffer";
            return null;
        }
        int w = built.width, h = built.height;
        if (dx1 < dx0 || dz1 < dz0) {
            report.colorFallback = "empty dirty area";
            return null;
        }
        long area = (long) (dx1 - dx0 + 1) * (dz1 - dz0 + 1);
        if (area > Math.max(4_000_000L, (long) w * h / 3)) {
            report.colorFallback = "dirty area too large";
            return null;
        }
        boolean contours = effectiveContours();
        if (contours != tc.contourEnabled) {
            report.colorFallback = "contour mode changed";
            return null;
        }
        // any water in the changed neighbourhood needs the water-depth/blur rebuild
        int mx0 = Math.max(0, dx0 - 3), mz0 = Math.max(0, dz0 - 3);
        int mx1 = Math.min(w - 1, dx1 + 3), mz1 = Math.min(h - 1, dz1 + 3);
        for (int z = mz0; z <= mz1; z++) {
            for (int x = mx0; x <= mx1; x++) {
                int i = z * w + x;
                if (rawWater(built.pixels[i]) || rawWater(prevSnap.pixels[i])) {
                    report.colorFallback = "water in changed area";
                    return null;
                }
            }
        }
        // raw heights / water flag for the changed rectangle
        for (int z = dz0; z <= dz1; z++) {
            for (int x = dx0; x <= dx1; x++) {
                int i = z * w + x;
                long p = built.pixels[i];
                tc.topArr[i] = rawTop(p);
                tc.isWaterPix[i] = rawWater(p);
            }
        }
        // any ramp change recolours the whole map, so it must be rejected before touching colours
        int[] ramp = rampParams(tc.topArr, tc.isWaterPix, sea, w, h);
        if (ramp[0] != tc.lo || ramp[1] != tc.hi || ramp[2] != tc.rampLo || ramp[3] != tc.rampHi) {
            report.colorFallback = "colour ramp changed";
            return null;
        }
        boolean[] oldContour = tc.contour;
        boolean[] newContour = computeContour(tc.topArr, tc.isWaterPix, tc.lo, tc.hi, w, h, contours, null);
        // contour fragments are filtered by connected area, so a local edit can toggle a whole
        // contour line: include every changed mask pixel, or fall back when that area explodes
        int contourDiff = 0;
        int ix0 = Integer.MAX_VALUE, iz0 = Integer.MAX_VALUE;
        int ix1 = Integer.MIN_VALUE, iz1 = Integer.MIN_VALUE;
        if (oldContour != null && oldContour.length == newContour.length) {
            for (int z = 0; z < h; z++) {
                int row = z * w;
                for (int x = 0; x < w; x++) {
                    if (oldContour[row + x] != newContour[row + x]) {
                        contourDiff++;
                        if (x < ix0) ix0 = x;
                        if (x > ix1) ix1 = x;
                        if (z < iz0) iz0 = z;
                        if (z > iz1) iz1 = z;
                    }
                }
            }
        } else {
            contourDiff = Integer.MAX_VALUE;
        }
        if (contourDiff > 500_000) {
            report.colorFallback = "contour diff too large";
            return null;
        }
        tc.contour = newContour;
        TerrainCache updated = new TerrainCache(built, sea, tc.fingerprint, tc.topArr,
                tc.isWaterPix, tc.contour, tc.depthMap, tc.lo, tc.hi, tc.rampLo, tc.rampHi,
                tc.adaptive, w, h, built.pixelBlocks);
        updated.contourEnabled = contours;
        terrainCache = updated;
        // hillshade and coastline shading read one neighbouring pixel, so colours need two pixels
        int cx0 = Math.max(0, dx0 - 2), cz0 = Math.max(0, dz0 - 2);
        int cx1 = Math.min(w - 1, dx1 + 2), cz1 = Math.min(h - 1, dz1 + 2);
        if (contourDiff > 0) {
            cx0 = Math.min(cx0, ix0);
            cz0 = Math.min(cz0, iz0);
            cx1 = Math.max(cx1, ix1);
            cz1 = Math.max(cz1, iz1);
        }
        long patchArea = (long) (cx1 - cx0 + 1) * (cz1 - cz0 + 1);
        if (patchArea > Math.max(8_000_000L, (long) w * h / 2)) {
            report.colorFallback = "colour patch too large";
            return null;
        }
        int[] out = cf.rgb.clone();
        boolean blocks = MapStyles.isBlocks(style);
        for (int z = cz0; z <= cz1; z++) {
            for (int x = cx0; x <= cx1; x++) {
                int i = z * w + x;
                out[i] = blocks ? colorBlocksAt(updated, i, x, z) : colorAt(updated, style, i, x, z);
            }
        }
        report.contourDiff = contourDiff;
        return new ColorPatch(out, cx0, cz0, cx1, cz1, contourDiff);
    }

    private int[] colorize(TerrainCache tc, String style) {
        progress = 93;
        int[] out = new int[tc.width * tc.height];
        final int fw = tc.width;
        final int fh = tc.height;
        final String fStyle = style;
        final boolean blocks = MapStyles.isBlocks(style);
        final TerrainCache fTc = tc;
        parallelRows(fh, (z0, z1) -> {
            for (int z = z0; z < z1; z++) {
                if ((z & 63) == 0 && currentRenderToken() != 0
                        && currentRenderToken() != refreshToken.get()) return;
                int row = z * fw;
                if (blocks) {
                    for (int x = 0; x < fw; x++) {
                        out[row + x] = colorBlocksAt(fTc, row + x, x, z);
                    }
                } else {
                    for (int x = 0; x < fw; x++) {
                        out[row + x] = colorAt(fTc, fStyle, row + x, x, z);
                    }
                }
            }
        });
        return out;
    }

    /**
     * Colour of one pixel in the six height palettes. Shared by the full {@link #colorize} pass and
     * the incremental colour patch so both always produce exactly the same colours.
     */
    private static int colorAt(TerrainCache tc, String style, int idx, int x, int z) {
        int top = tc.topArr[idx];
        if (top == Integer.MIN_VALUE) return 0;
        boolean water = tc.isWaterPix[idx];
        int rgb = water
                ? MapStyles.waterColor(style, Math.round(VoxyMapConfig.DRAW_WATER_DEPTH.get() ? tc.depthMap[idx] : 1f))
                : MapStyles.landColor(style, top, tc.sea, tc.rampLo, tc.rampHi, tc.adaptive);
        return applyShade(rgb, shadeAt(tc, style, idx, x, z, water));
    }

    /**
     * Colour of one pixel in the seventh "blocks" style: land = surface material colour, water = the
     * existing {@code current} water palette multiplied by the biome water colour (normalised to
     * plains so the depth gradient and the palette's hue survive). Both are then multiplied by the
     * same hillshade as every palette.
     *
     * <p>Biome tinting follows vanilla: grass uses {@code Biome#getGrassColor(x, z)} (only the
     * swamp/mangrove-swamp modifiers depend on the position; dark forest is a flat transform),
     * foliage uses the flat per-biome {@code getFoliageColor()}. The {@code biomeColors} config
     * switch falls back to the palette's static class colours and disables the water tint.</p>
     */
    private static int colorBlocksAt(TerrainCache tc, int idx, int x, int z) {
        int top = tc.topArr[idx];
        if (top == Integer.MIN_VALUE) return 0;
        long packed = tc.snapshot.pixels[idx];
        int biome = (int) ((packed >>> 53) & SurfaceClassTable.BIOME_MASK);
        boolean water = tc.isWaterPix[idx];
        boolean biomeColors = VoxyMapConfig.BIOME_COLORS.get();
        int rgb;
        if (water) {
            int depth = Math.round(VoxyMapConfig.DRAW_WATER_DEPTH.get() ? tc.depthMap[idx] : 1f);
            // vanilla water colour × water texture average × current depth falloff, alpha-composited
            // over an estimated sea floor (vanilla water is translucent; pure tint looks oversaturated)
            rgb = biomeColors
                    ? MapStyles.compositeWater(BiomeTintTable.INSTANCE.water(biome), depth)
                    : MapStyles.waterColor("current", depth);
        } else {
            int slot = (int) ((packed >>> 40) & SurfaceClassTable.SLOT_MASK);
            if (slot == 0) MapPerf.INSTANCE.debugSlot0Pixels.increment();
            if (slot == 0 && (DEBUG_FALLBACK || VoxyMapConfig.DEBUG_MISSING_BLOCKS.get())) {
                // unambiguous marker for missing palette entries (grey is legit stone terrain)
                MapPerf.INSTANCE.debugFallbackPixels.increment();
                return 0xFFFF00FF;
            }
            if (!biomeColors) {
                rgb = SurfaceClassTable.INSTANCE.colorOf(slot);
            } else {
                switch (SurfaceClassTable.INSTANCE.tintOf(slot)) {
                    case SurfaceClassTable.TINT_GRASS -> {
                        // vanilla grass tint is per block position (swamp noise); use the pixel centre
                        int wx = (int) (tc.snapshot.minWX + (long) x * tc.snapshot.pixelBlocks
                                + tc.snapshot.pixelBlocks / 2);
                        int wz = (int) (tc.snapshot.minWZ + (long) z * tc.snapshot.pixelBlocks
                                + tc.snapshot.pixelBlocks / 2);
                        rgb = BiomeTintTable.INSTANCE.grass(biome, wx, wz);
                    }
                    case SurfaceClassTable.TINT_FOLIAGE -> rgb = BiomeTintTable.INSTANCE.foliage(biome);
                    case SurfaceClassTable.TINT_DRY_FOLIAGE ->
                            rgb = BiomeTintTable.INSTANCE.dryFoliage(biome);
                    default -> rgb = SurfaceClassTable.INSTANCE.colorOf(slot);
                }
            }
        }
        return applyShade(rgb, shadeAt(tc, "blocks", idx, x, z, water));
    }

    /**
     * Hillshade / contour / coast darkening shared by every style. Keeping this in one helper makes
     * the material style use exactly the same terrain shading as the six existing palettes.
     */
    /**
     * Directional shading shared by the 2D map colours. The advanced 3D shader mirrors this exact
     * formula (same light direction, strength, ambient and per-style factor) so both views look
     * like they are lit by the same sun; see {@link #lightStyleFactor}.
     */
    private static float shadeAt(TerrainCache tc, String style, int idx, int x, int z, boolean water) {
        final int fw = tc.width;
        final int fh = tc.height;
        boolean drawHillshade = VoxyMapConfig.DRAW_HILLSHADE.get();
        float shade = 1f;
        if (drawHillshade && x > 0 && z > 0 && x < fw - 1 && z < fh - 1) {
            int nb0, nb1, nb2, nb3;
            // Land uses the raw (unsmoothed) heights: the 3D mesher derives its normals from the raw
            // surface, so using the 3x3-smoothed field here averaged small relief away and made the
            // 2D map look flatter than the 3D view.
            // Water is different: its colour comes from the blurred depthMap (water blur), so the
            // shading must use the same blurred depth field, otherwise the smooth water colour got
            // a sharp, noisy hillshade. Depth acts as -height for the normal gradient.
            if (water) {
                float d0 = tc.depthMap[idx - 1];
                float d1 = tc.depthMap[idx + 1];
                float d2 = tc.depthMap[idx - fw];
                float d3 = tc.depthMap[idx + fw];
                float wstep = 2f * tc.pixelBlocks;
                float wnx = (d1 - d0) / wstep;
                float wnz = (d3 - d2) / wstep;
                float wl = (float) Math.sqrt(wnx * wnx + 1f + wnz * wnz);
                float lx2 = -0.55f, ly2 = 0.70f, lz2 = -0.55f;
                float ll2 = (float) Math.sqrt(lx2 * lx2 + ly2 * ly2 + lz2 * lz2);
                float dw = (wnx * lx2 + ly2 + wnz * lz2) / (wl * ll2);
                float strengthW = VoxyMapConfig.LIGHT_STRENGTH.get() / 100f;
                float ambientW = VoxyMapConfig.LIGHT_AMBIENT.get() / 100f;
                float scaleW = lightStyleFactor(style, true);
                float directionalW = 1f + strengthW * scaleW * 1.9f * (dw - ly2 / ll2);
                directionalW = Math.max(0.42f, Math.min(1.38f, directionalW));
                shade = ambientW + (1f - ambientW) * directionalW;
                return shade;
            } else {
                nb0 = tc.topArr[idx - 1];
                nb1 = tc.topArr[idx + 1];
                nb2 = tc.topArr[idx - fw];
                nb3 = tc.topArr[idx + fw];
            }
            // Empty columns carry Integer.MIN_VALUE, which used to skip the shading entirely: the
            // outer ring of an End island then stayed at the raw palette colour. The End's void is
            // a real cliff edge, so give it the world bottom and let the normal gradient shade it.
            if (dimensionRules.voidLock) {
                if (nb0 == Integer.MIN_VALUE) nb0 = 0;
                if (nb1 == Integer.MIN_VALUE) nb1 = 0;
                if (nb2 == Integer.MIN_VALUE) nb2 = 0;
                if (nb3 == Integer.MIN_VALUE) nb3 = 0;
            }
            if (nb0 != Integer.MIN_VALUE && nb1 != Integer.MIN_VALUE
                    && nb2 != Integer.MIN_VALUE && nb3 != Integer.MIN_VALUE) {
                float step = 2f * tc.pixelBlocks;
                float dzdx = (nb1 - nb0) / step;
                float dzdy = (nb3 - nb2) / step;
                float nx = -dzdx, ny = 1f, nz = -dzdy;
                float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                final float lx = -0.55f, ly = 0.70f, lz = -0.55f;
                final float ll = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
                float d = (nx * lx + ny * ly + nz * lz) / (nl * ll);
                float strength = VoxyMapConfig.LIGHT_STRENGTH.get() / 100f;
                float ambient = VoxyMapConfig.LIGHT_AMBIENT.get() / 100f;
                float scale = lightStyleFactor(style, water);
                float directional = 1f + strength * scale * 1.9f * (d - ly / ll);
                directional = Math.max(0.42f, Math.min(1.38f, directional));
                shade = ambient + (1f - ambient) * directional;
            }
        }
        if (!water) {
            if (tc.contour[idx]) shade *= "nautical".equals(style) ? 0.62f : 0.70f;
            boolean coast = (x < fw - 1 && tc.isWaterPix[idx + 1]) || (z < fh - 1 && tc.isWaterPix[idx + fw])
                    || (x > 0 && tc.isWaterPix[idx - 1]) || (z > 0 && tc.isWaterPix[idx - fw]);
            if (coast) shade *= 0.70f;
        }
        return shade;
    }

    /**
     * Relative directional-light strength per style. "blocks" is the reference (1.0) because the
     * advanced 3D view uses exactly the same lighting; the height palettes keep a slightly softer
     * look and nautical is deliberately nearly flat. Water is shaded from its floor but weakly.
     */
    public static float lightStyleFactor(String style, boolean water) {
        if (water) return 0.4f;
        if ("nautical".equals(style)) return 0.3f;
        if ("blocks".equals(style)) return 1.0f;
        return 0.7f;
    }
    private static int applyShade(int rgb, float shade) {
        int r = Math.max(0, Math.min(255, (int) (((rgb >> 16) & 0xFF) * shade)));
        int g = Math.max(0, Math.min(255, (int) (((rgb >> 8) & 0xFF) * shade)));
        int b = Math.max(0, Math.min(255, (int) ((rgb & 0xFF) * shade)));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }



}

