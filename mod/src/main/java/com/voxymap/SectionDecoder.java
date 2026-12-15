package com.voxymap;

import com.github.luben.zstd.Zstd;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import java.util.Set;

/**
 * Decodes one compressed Voxy section into the packed per-column format (see {@link VoxyMerge}).
 *
 * <p>Kept free of Minecraft types so the offline tools and the unit test can drive the very same
 * code that the tile builder runs (see {@code tools/section-decoder-test}).</p>
 *
 * <p>Performance notes, all measured on a real save with {@code poc/DecodeBench}: the section is
 * decoded hundreds of times per tile, so the hot loop avoids per-section allocation (thread-local
 * index and decompression scratch buffers), copies the LUT index array in one bulk operation, and
 * stops scanning a column as soon as both the surface and the floor are known (the remaining rows
 * can no longer change either).</p>
 */
final class SectionDecoder {
    static final int VOL = 32 * 32 * 32;
    private static final long BLOCK_MASK = (1L << 20) - 1;
    private static final long AIR_MASK = BLOCK_MASK << 27;

    /** Material class of a block-state id (the real table in game, a stub offline). */
    interface SlotLookup {
        int slotOf(long blockId);
    }

    /** Decoded columns plus the number of columns whose material class was unknown (diagnostics). */
    record Result(long[] cols, int fallbackCols) {
    }

    /**
     * Scratch buffer for a section's LUT indices, reused per thread. Each decode consumes it inside
     * the call, and a fresh 64 KiB array per section is pure GC pressure.
     */
    private static final ThreadLocal<short[]> IDX_SCRATCH =
            ThreadLocal.withInitial(() -> new short[VOL]);
    /**
     * Scratch decompression target, reused per thread: a section decompresses to ~67 KiB and the
     * tile builder decodes hundreds of them in a burst.
     */
    private static final ThreadLocal<byte[]> DECOMP_SCRATCH = new ThreadLocal<>();

    private SectionDecoder() {
    }

    /**
     * Water ids as a primitive array, cached by the identity of the published set. The mapping scan
     * replaces the whole set on refresh, so the reference is a safe cache key; this removes one
     * {@code Long} boxing + hash lookup per decoded column (1024 per section).
     */
    private record WaterCache(Set<Long> source, int[] ids) {
    }
    private static volatile WaterCache waterCache;

    static int[] waterIdsOf(Set<Long> waterIds) {
        if (waterIds == null || waterIds.isEmpty()) return EMPTY_IDS;
        WaterCache cached = waterCache;
        if (cached != null && waterIds == cached.source()) return cached.ids();
        int[] ids = new int[waterIds.size()];
        int k = 0;
        for (Long v : waterIds) {
            if (v != null) ids[k++] = v.intValue();
        }
        if (k != ids.length) ids = java.util.Arrays.copyOf(ids, k);
        waterCache = new WaterCache(waterIds, ids);
        return ids;
    }

    private static final int[] EMPTY_IDS = new int[0];

    static boolean isWater(int blockId, int[] waterIds) {
        for (int w : waterIds) {
            if (w == blockId) return true;
        }
        return false;
    }

    /**
     * @param key    section key (LOD level in the top bits, section Y in bits 52-59)
     * @param waterIds block-state ids that count as water, or null for "none"
     * @return 1024 packed columns plus the unknown-material count, or null when undecodable
     */
    static Result columns(long key, byte[] val, Set<Long> waterIds, boolean buriedRule,
                          boolean skipCeiling, SlotLookup slots) {
        byte[] d = decompress(val);
        if (d == null || d.length < 16 + VOL * 2) return null;
        ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        bb.getLong();
        long meta = bb.getLong();
        int lutSize = (int) (meta & 0xFFFF);
        int base = 16;
        int lutBase = base + VOL * 2;
        if (lutSize <= 0 || lutSize > (1 << 16) || lutBase + lutSize * 8L > d.length) return null;
        short[] idx = IDX_SCRATCH.get();
        copyShorts(bb, base, idx);
        long[] lut = new long[lutSize];
        copyLongs(bb, lutBase, lut, lutSize);
        final int[] water = waterIdsOf(waterIds);

        int sy = (int) ((key << 4) >> 56);
        int scale = 1 << (int) ((key >>> 60) & 0xF);
        long[] cols = new long[1024];
        int fallbackCols = 0;
        for (int c = 0; c < 1024; c++) {
            int x = c & 31;
            int z = c >> 5;
            int topY = -1;
            boolean topFluid = false;
            int solidY = -1;
            long topVox = 0;
            boolean sawAir = false;
            for (int y = 31; y >= 0; y--) {
                int li = idx[(y << 10) | (z << 5) | x] & 0xFFFF;
                if (li >= lutSize) continue;
                long voxel = lut[li];
                if ((voxel & AIR_MASK) == 0) {
                    sawAir = true;
                    continue;
                }
                boolean fluid = isWater((int) ((voxel >>> 27) & BLOCK_MASK), water);
                // nether: the solid cap above the first air gap is the roof, not terrain
                if (skipCeiling && !sawAir) continue;
                if (topY < 0) {
                    topY = y;
                    topFluid = fluid;
                    topVox = voxel;
                }
                if (!fluid && y > solidY) solidY = y;
                // Both answers are final once a solid is seen below the top: everything further down
                // is below the surface and cannot change top/floor. Solid sections stop after one
                // row instead of scanning all 32.
                if (topY >= 0 && solidY >= 0) break;
                if (skipCeiling) break;
            }
            if (topY < 0 && solidY < 0) {
                // all-air column: keep the "empty section" distinction the merge needs
                cols[c] = VoxyMerge.EMPTY_COLUMN;
                continue;
            }
            int topWorld = topY >= 0
                    ? (topFluid ? (sy * 32 + topY) * scale + scale - 1 : (sy * 32 + topY) * scale)
                    : VoxyMerge.NO_TOP;
            // a solid column reaching the section ceiling is a buried slice, not terrain
            if (buriedRule && topY >= 0 && topY == 31 && !topFluid) topWorld = VoxyMerge.NO_TOP;
            // Use the voxel base for solid terrain: a lvl4 voxel covers 16 blocks, and its top would
            // report y=79 for a flat y=64 surface. Water keeps the voxel top so the sea surface stays
            // at the fluid height.
            int solidWorld = solidY >= 0 ? (sy * 32 + solidY) * scale : VoxyMerge.NO_SOLID;
            long out = (((long) (topWorld + 32768)) << 24) | ((solidWorld + 32768) & 0xFFFF);
            if (topFluid) out |= (1L << 52);
            out |= ((long) (((topVox >>> 47) & 0x1FF))) << 53;
            // surface material class of the visible voxel (0 = unknown), see SurfaceClassTable
            if (topY >= 0) {
                int slot = slots.slotOf((topVox >>> 27) & BLOCK_MASK);
                if (slot == 0) fallbackCols++;
                out |= ((long) (slot & 0xFF)) << 40;
            }
            cols[c] = out;
        }
        return new Result(cols, fallbackCols);
    }

    /**
     * Raw voxels of one compressed section: {@code data[(y << 10) | (z << 5) | x]}, {@code y} being
     * the section-local Y. A LUT index past the table is expanded as air (the same meaning the
     * column decoder gives it: nothing there).
     *
     * <p>Only the Nether roof rule uses this: it has to look at the whole column (solid runs and air
     * gaps), not just at the first solid below a gap, so it cannot work on packed columns.</p>
     */
    static long[] voxels(byte[] val) {
        byte[] d = decompress(val);
        if (d == null || d.length < 16 + VOL * 2) return null;
        ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        bb.getLong();
        long meta = bb.getLong();
        int lutSize = (int) (meta & 0xFFFF);
        int base = 16;
        int lutBase = base + VOL * 2;
        if (lutSize <= 0 || lutSize > (1 << 16) || lutBase + lutSize * 8L > d.length) return null;
        long[] lut = new long[lutSize];
        copyLongs(bb, lutBase, lut, lutSize);
        short[] idx = IDX_SCRATCH.get();
        copyShorts(bb, base, idx);
        long[] out = new long[VOL];
        for (int i = 0; i < VOL; i++) {
            int li = idx[i] & 0xFFFF;
            out[i] = li < lutSize ? lut[li] : 0L;
        }
        return out;
    }

    /** Bulk-copies {@code VOL} little-endian shorts starting at {@code base} into {@code dst}. */
    static void copyShorts(ByteBuffer bb, int base, short[] dst) {
        ByteBuffer view = bb.duplicate();
        view.position(base);
        view.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(dst, 0, VOL);
    }

    static void copyLongs(ByteBuffer bb, int base, long[] dst, int count) {
        if (count <= 0) return;
        ByteBuffer view = bb.duplicate();
        view.position(base);
        view.slice().order(ByteOrder.LITTLE_ENDIAN).asLongBuffer().get(dst, 0, count);
    }

    /**
     * @return a per-thread scratch buffer holding the decompressed frame. Valid until the next call
     *         on the same thread; every caller consumes it immediately.
     */
    static byte[] decompress(byte[] in) {
        try {
            long sz = Zstd.getFrameContentSize(in);
            if (sz > 0 && sz < 50_000_000) {
                byte[] dst = DECOMP_SCRATCH.get();
                if (dst == null || dst.length < sz) {
                    dst = new byte[(int) sz];
                    DECOMP_SCRATCH.set(dst);
                }
                long got = Zstd.decompress(dst, in);
                return got == sz ? dst : null;
            }
            try (com.github.luben.zstd.ZstdInputStream z =
                         new com.github.luben.zstd.ZstdInputStream(new ByteArrayInputStream(in))) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(700_000);
                z.transferTo(bos);
                return bos.toByteArray();
            }
        } catch (Exception e) {
            return null;
        }
    }

}


