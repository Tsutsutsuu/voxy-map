package com.voxymap;

/**
 * Nether roof rule: computes the visible height of every map pixel from the whole column instead of
 * from single sections.
 *
 * <p>The Nether's playable space sits under a bedrock roof (Y 120-127); everything above Y=127 is
 * above the roof and ignored. A column's surface is the first solid <em>below the first real
 * opening</em>: scan down from Y=127, discard solids, and when {@link #ROOF_AIR_BLOCKS} consecutive
 * air world blocks appear the discard phase ends and the next solid is the surface. A column that
 * never opens up (solid all the way down) reports its highest solid at or below the cap - the roof -
 * instead of the hole the per-section heuristic used to leave.</p>
 *
 * <p>Because the decision depends on the stack above a section, sections are replayed top-down per
 * LOD level while a per-pixel state (air run + phase) carries it downwards. Levels run finest first,
 * so a pixel is only filled by a coarser level when the finer one had no data for it - the same
 * "finest wins" rule {@link VoxyMerge} applies elsewhere.</p>
 *
 * <p>All sections of one section-row are aggregated into a per-pixel mask <em>before</em> the scan
 * runs: at a map scale above 1 a pixel can cover blocks from two neighbouring sections, and running
 * the scan per section would consume the same Y rows twice.</p>
 *
 * <p>Kept free of Minecraft and RocksDB types so the offline probe can drive the very same code (see
 * {@code poc/NetherRooflineCheck.java}).</p>
 */
final class NetherRoof {
    /** Nether playable space ends at the bedrock roof; everything above it is ignored. */
    static final int ROOF_CAP = 127;
    /**
     * A run of this many consecutive air <em>world blocks</em> ends the "discard the roof" phase.
     * Raised from 3 to 8 so that only a real open space counts: a 3-7 block pocket between rock
     * layers is a crack or a low crawl space, not the surface the map should show.
     */
    static final int ROOF_AIR_BLOCKS = 8;
    /** 20-bit block id shifted by 27; zero means air (same layout as the section decoder). */
    private static final long AIR_MASK = ((1L << 20) - 1) << 27;
    /** Sections decoded per batch: bounds the raw voxel arrays held in memory (256 KiB each). */
    private static final int DECODE_BATCH = 24;

    /** Raw voxels of a batch of sections; {@code null} entries mean "no data". */
    interface BatchSource {
        /** @return raw section arrays for the keys {@code [from, to)} of {@code keys}. */
        long[][] voxels(long[] keys, int from, int to) throws Exception;
    }

    /** Material class of a block-state id (the real table in game, a stub offline). */
    interface SlotLookup {
        int slotOf(long blockId);
    }

    private NetherRoof() {
    }

    /**
     * @param keys        section keys of one tile (sorted by LOD level, then Y), as the index stores
     *                    them
     * @param pixelBlocks blocks per map pixel (the map scale)
     * @param minWX/minWZ world origin the tile pixel grid is aligned to
     * @param maxLod      coarsest level to consider
     * @return packed pixels (same layout as {@link VoxyMerge}), or null when nothing was found
     */
    static long[] build(int tx, int tz, long[] keys, int pixelBlocks, long minWX, long minWZ,
                        int maxLod, int tilePixels, BatchSource source, SlotLookup slots)
            throws Exception {
        final int n = tilePixels * tilePixels;
        long[] pixels = new long[n];
        java.util.Arrays.fill(pixels, VoxyMerge.LONG_EMPTY);
        long tileX0 = minWX + (long) tx * tilePixels * pixelBlocks;
        long tileZ0 = minWZ + (long) tz * tilePixels * pixelBlocks;
        State st = new State(pixels, n, tileX0, tileZ0, pixelBlocks, tilePixels);

        int from = 0;
        while (from < keys.length) {
            int level = (int) ((keys[from] >>> 60) & 0xF);
            int to = from;
            while (to < keys.length && (int) ((keys[to] >>> 60) & 0xF) == level) to++;
            if (level <= maxLod) applyLevel(level, keys, from, to, st, source, slots);
            from = to;
        }
        boolean any = false;
        for (long p : pixels) {
            if (p != VoxyMerge.LONG_EMPTY) {
                any = true;
                break;
            }
        }
        return any ? pixels : null;
    }

    /** Per-pixel state of the roof scan, plus the geometry it is indexed against. */
    private static final class State {
        final long[] pixels;
        final byte[] airRun;
        /** 0 = still discarding roof solids, 1 = below the opening, waiting for the first solid. */
        final byte[] phase;
        /** whether this level saw any solid in the column (drives the "never opened" fallback). */
        final boolean[] hasSolid;
        final int[] fallbackY;
        /** block id + biome of the highest solid, for the fallback answer. */
        final int[] fallbackCell;
        /** per-pixel solid mask of the section row being applied */
        final int[] rowMask;
        /** per pixel and local Y: block id + biome of a solid voxel there (run tops only) */
        final int[] cellAt;
        final long tileX0, tileZ0;
        final int pixelBlocks, tilePixels;

        State(long[] pixels, int n, long tileX0, long tileZ0, int pixelBlocks, int tilePixels) {
            this.pixels = pixels;
            this.airRun = new byte[n];
            this.phase = new byte[n];
            this.hasSolid = new boolean[n];
            this.fallbackY = new int[n];
            this.fallbackCell = new int[n];
            this.rowMask = new int[n];
            this.cellAt = new int[n * 32];
            this.tileX0 = tileX0;
            this.tileZ0 = tileZ0;
            this.pixelBlocks = pixelBlocks;
            this.tilePixels = tilePixels;
        }

        void resetLevel() {
            java.util.Arrays.fill(airRun, (byte) 0);
            java.util.Arrays.fill(phase, (byte) 0);
            java.util.Arrays.fill(hasSolid, false);
        }
    }

    private static void applyLevel(int level, long[] keys, int from, int to, State st,
                                   BatchSource source, SlotLookup slots) throws Exception {
        final int scale = 1 << level;
        // 8 world blocks expressed in this level's voxels: a coarse voxel is several blocks tall, so
        // a coarse level needs fewer of them (never less than one).
        final int need = Math.max(1, (ROOF_AIR_BLOCKS + scale - 1) / scale);
        int maxSy = 0;
        for (int i = from; i < to; i++) maxSy = Math.max(maxSy, (int) ((keys[i] << 4) >> 56));
        st.resetLevel();
        for (int sy = maxSy; sy >= 0; sy--) {
            if ((long) sy * 32 * scale > ROOF_CAP) continue;      // entirely above the roof
            int count = 0;
            for (int i = from; i < to; i++) if ((int) ((keys[i] << 4) >> 56) == sy) count++;
            if (count == 0) continue;
            long[] group = new long[count];
            int k = 0;
            for (int i = from; i < to; i++) {
                if ((int) ((keys[i] << 4) >> 56) == sy) group[k++] = keys[i];
            }
            // 1) aggregate every section of this section row into one mask per pixel
            java.util.Arrays.fill(st.rowMask, 0);
            java.util.Arrays.fill(st.cellAt, 0);
            for (int start = 0; start < count; start += DECODE_BATCH) {
                int end = Math.min(count, start + DECODE_BATCH);
                long[][] raws = source.voxels(group, start, end);
                for (int q = 0; q < end - start; q++) {
                    if (raws == null || raws[q] == null) continue;
                    aggregateSection(group[start + q], raws[q], scale, st);
                }
            }
            // 2) run the scan once per pixel, now that the whole row is known
            for (int i = 0; i < st.pixels.length; i++) {
                if (st.pixels[i] != VoxyMerge.LONG_EMPTY) continue;
                applyMask(level, st.rowMask[i], sy, scale, need, i, st, slots);
            }
        }
        // "Never opened" answer for this level: the highest solid at or below the cap.
        for (int i = 0; i < st.pixels.length; i++) {
            if (st.pixels[i] == VoxyMerge.LONG_EMPTY && st.hasSolid[i]) {
                writePixel(st.pixels, i, st.fallbackY[i], st.fallbackCell[i], level, slots);
            }
        }
    }

    /**
     * ORs one section's voxels into the per-pixel mask of the current section row and records the
     * block at each solid-run top, which is the only block the scan can ever resolve onto.
     */
    private static void aggregateSection(long key, long[] raw, int scale, State st) {
        final int tp = st.tilePixels;
        final int pb = st.pixelBlocks;
        int sx = (int) ((key << 36) >> 40);
        int sz = (int) ((key << 12) >> 40);
        int secBlocks = 32 * scale;
        long wx0 = (long) sx * secBlocks;
        long wz0 = (long) sz * secBlocks;
        int secPx0 = Math.max(0, (int) Math.floorDiv(wx0 - st.tileX0, pb));
        int secPx1 = Math.min(tp - 1, (int) Math.floorDiv(wx0 + secBlocks - 1 - st.tileX0, pb));
        int secPz0 = Math.max(0, (int) Math.floorDiv(wz0 - st.tileZ0, pb));
        int secPz1 = Math.min(tp - 1, (int) Math.floorDiv(wz0 + secBlocks - 1 - st.tileZ0, pb));
        if (secPx0 > secPx1 || secPz0 > secPz1) return;
        // Once every pixel the section covers is resolved its voxels cannot change anything: this is
        // what keeps a far tile cheap, because most columns resolve in the top section row.
        boolean anyOpen = false;
        for (int pz = secPz0; pz <= secPz1 && !anyOpen; pz++) {
            int row = pz * tp;
            for (int px = secPx0; px <= secPx1; px++) {
                if (st.pixels[row + px] == VoxyMerge.LONG_EMPTY) {
                    anyOpen = true;
                    break;
                }
            }
        }
        if (!anyOpen) return;
        for (int vz = 0; vz < 32; vz++) {
            long wz = wz0 + (long) vz * scale;
            int pz0 = (int) Math.floorDiv(wz - st.tileZ0, pb);
            int pz1 = (int) Math.floorDiv(wz + scale - 1 - st.tileZ0, pb);
            if (pz1 < 0 || pz0 >= tp) continue;
            if (pz0 < 0) pz0 = 0;
            if (pz1 >= tp) pz1 = tp - 1;
            for (int vx = 0; vx < 32; vx++) {
                long wx = wx0 + (long) vx * scale;
                int px0 = (int) Math.floorDiv(wx - st.tileX0, pb);
                int px1 = (int) Math.floorDiv(wx + scale - 1 - st.tileX0, pb);
                if (px1 < 0 || px0 >= tp) continue;
                if (px0 < 0) px0 = 0;
                if (px1 >= tp) px1 = tp - 1;
                int c = (vz << 5) | vx;
                int mask = 0;
                for (int y = 0; y < 32; y++) {
                    if ((raw[c | (y << 10)] & AIR_MASK) != 0) mask |= 1 << y;
                }
                if (mask == 0) continue;
                for (int pz = pz0; pz <= pz1; pz++) {
                    int row = pz * tp;
                    for (int px = px0; px <= px1; px++) st.rowMask[row + px] |= mask;
                }
                // run tops only: the aggregated mask's first solid below an opening is always the
                // top of some voxel's own solid run
                int bit = 1;
                for (int y = 0; y < 32; y++) {
                    if ((mask & bit) != 0 && (y == 31 || (mask & (bit << 1)) == 0)) {
                        int cell = packCell(raw[c | (y << 10)]);
                        if (cell != 0) {
                            for (int pz = pz0; pz <= pz1; pz++) {
                                int row = pz * tp;
                                for (int px = px0; px <= px1; px++) {
                                    st.cellAt[(row + px) * 32 + y] = cell;
                                }
                            }
                        }
                    }
                    bit <<= 1;
                }
            }
        }
    }

    /** Runs the top-down roof scan for one pixel against this section row's aggregated mask. */
    private static void applyMask(int level, int agg, int sy, int scale, int need, int idx,
                                  State st, SlotLookup slots) {
        if (agg == 0) {
            // entirely air: it only advances the "discard" run length
            if (st.phase[idx] == 0) {
                int run = st.airRun[idx];
                for (int y = 31; y >= 0; y--) {
                    long worldY = (long) (sy * 32 + y) * scale;
                    if (worldY > ROOF_CAP) continue;
                    if (++run >= need) {
                        st.phase[idx] = 1;
                        st.airRun[idx] = 0;
                        return;
                    }
                }
                st.airRun[idx] = (byte) run;
            }
            return;
        }
        int run = st.airRun[idx];
        int ph = st.phase[idx];
        for (int y = 31; y >= 0; y--) {
            long worldY = (long) (sy * 32 + y) * scale;
            if (worldY > ROOF_CAP) continue;      // above the roof: not part of the column
            if (((agg >>> y) & 1) != 0) {
                run = 0;
                if (!st.hasSolid[idx]) {
                    st.hasSolid[idx] = true;
                    st.fallbackY[idx] = (int) worldY;
                    st.fallbackCell[idx] = st.cellAt[idx * 32 + y];
                }
                if (ph == 1) {
                    writePixel(st.pixels, idx, (int) worldY, st.cellAt[idx * 32 + y], level, slots);
                    return;
                }
            } else if (ph == 0) {
                if (++run >= need) {
                    ph = 1;
                    run = 0;
                }
            }
        }
        st.airRun[idx] = (byte) run;
        st.phase[idx] = (byte) ph;
    }

    /** Block-state id (20 bits) + biome (9 bits) of one voxel, compact enough for the per-row table. */
    private static int packCell(long voxel) {
        int blockId = (int) ((voxel >>> 27) & 0xFFFFF);
        int biome = (int) ((voxel >>> 47) & 0x1FF);
        return (blockId & 0xFFFFF) | (biome << 20);
    }

    /**
     * Writes a finished Nether column. Dry terrain only: the visible height is both top and floor,
     * exactly what {@link VoxyMerge#mergeColumn} produces for a solid surface, with the material
     * class and biome of the block that was picked.
     */
    private static void writePixel(long[] pixels, int idx, int height, int cell, int level,
                                   SlotLookup slots) {
        int blockId = cell & 0xFFFFF;
        int biome = (cell >>> 20) & 0x1FF;
        int slot = slots.slotOf(blockId);
        long out = (((long) (height + 32768)) << 24) | (((long) (height + 32768)) & 0xFFFF);
        out |= ((long) (slot & 0xFF)) << 40;
        out |= ((long) biome) << 53;
        out |= ((long) (level & 0xF)) << 48;
        out |= ((long) (level & 0xF)) << 16;
        pixels[idx] = out;
    }

    /** Height of a packed pixel, or {@link VoxyMerge#NO_TOP}. */
    static int heightOf(long packed) {
        if (packed == VoxyMerge.LONG_EMPTY) return VoxyMerge.NO_TOP;
        return (int) ((packed >>> 24) & 0xFFFF) - 32768;
    }
}


