package com.voxymap;

import java.util.Set;

/**
 * Decodes Voxy's live {@code WorldSection.copyData()} array into the same packed column format
 * used by the RocksDB full/incremental pipeline (see {@link VoxyMerge}).
 *
 * <p>{@code skipCeiling} is the legacy per-section Nether heuristic. The live tile path no longer
 * uses it for the Nether: a single section cannot decide a column (the roof rule needs the whole
 * stack above it), so the Nether is served by {@link NetherRoof} through the tile builder.</p>
 */
public final class VoxySectionDecoder {
    public static final int VOL = 32 * 32 * 32;
    private static final long BLOCK_MASK = (1L << 20) - 1;
    private static final long AIR_MASK = BLOCK_MASK << 27;

    private VoxySectionDecoder() {
    }

    public static long[] decode(long key, long[] data, Set<Long> waterIds,
                                boolean buriedRule, boolean skipCeiling) {
        if (data == null || data.length < VOL) return null;
        int lvl = (int) ((key >>> 60) & 0xF);
        int sy = (int) ((key << 4) >> 56);
        int scale = 1 << lvl;
        long[] cols = new long[1024];
        // The published set is stable between mapping scans; caching its primitive form here keeps
        // the per-column test free of Long boxing (same trick as SectionDecoder).
        int[] water = SectionDecoder.waterIdsOf(waterIds);
        for (int c = 0; c < 1024; c++) {
            int x = c & 31;
            int z = c >> 5;
            int topY = -1;
            boolean topFluid = false;
            int solidY = -1;
            long topVox = 0;
            boolean sawAir = false;
            for (int y = 31; y >= 0; y--) {
                long voxel = data[(y << 10) | (z << 5) | x];
                if ((voxel & AIR_MASK) == 0) {
                    sawAir = true;
                    continue;
                }
                boolean fluid = SectionDecoder.isWater((int) ((voxel >>> 27) & BLOCK_MASK), water);
                if (skipCeiling && !sawAir) continue;
                if (topY < 0) {
                    topY = y;
                    topFluid = fluid;
                    topVox = voxel;
                }
                if (!fluid && y > solidY) solidY = y;
                // nothing below the floor can change top/floor any more
                if (topY >= 0 && solidY >= 0) break;
                if (skipCeiling) break;
            }
            if (topY < 0 && solidY < 0) {
                cols[c] = VoxyMerge.EMPTY_COLUMN;
                continue;
            }
            int topWorld = topY >= 0
                    ? (topFluid ? (sy * 32 + topY) * scale + scale - 1 : (sy * 32 + topY) * scale)
                    : VoxyMerge.NO_TOP;
            if (buriedRule && topY >= 0 && topY == 31 && !topFluid) topWorld = VoxyMerge.NO_TOP;
            int solidWorld = solidY >= 0 ? (sy * 32 + solidY) * scale : VoxyMerge.NO_SOLID;
            long out = (((long) (topWorld + 32768)) << 24) | ((solidWorld + 32768) & 0xFFFF);
            if (topFluid) out |= (1L << 52);
            out |= ((long) (((topVox >>> 47) & 0x1FF))) << 53;
            if (topY >= 0) {
                int slot = SurfaceClassTable.INSTANCE.slotOf((topVox >>> 27) & BLOCK_MASK);
                out |= ((long) (slot & 0xFF)) << 40;
            }
            cols[c] = out;
        }
        return cols;
    }
}
