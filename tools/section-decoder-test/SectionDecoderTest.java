package com.voxymap;

import com.github.luben.zstd.Zstd;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/**
 * A/B test for {@link SectionDecoder}: the production decoder (bulk LUT copy, early exit, scratch
 * reuse) must produce exactly the packed columns of the original straightforward implementation.
 *
 * <p>Runs on synthetic sections (deterministic, no Minecraft, no RocksDB), covering both dimension
 * rules and the edge cases the optimisations could break: all-air columns, a surface on the section
 * ceiling, water on top of rock, water to the bottom, and a section decoded twice in a row through
 * the reused scratch buffers.</p>
 *
 * <pre>
 * javac -cp zstd.jar -d out stonecutter/src/main/java/com/voxymap/VoxyMerge.java \
 *       stonecutter/src/main/java/com/voxymap/MapPerf.java \
 *       stonecutter/src/main/java/com/voxymap/SectionDecoder.java \
 *       tools/section-decoder-test/SectionDecoderTest.java
 * java -cp zstd.jar:out com.voxymap.SectionDecoderTest
 * </pre>
 */
public final class SectionDecoderTest {
    private static final int VOL = 32 * 32 * 32;
    private static final long BLOCK_MASK = (1L << 20) - 1;
    private static final long AIR_MASK = BLOCK_MASK << 27;

    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        Set<Long> water = new HashSet<>(Arrays.asList(11L, 12L));
        SectionDecoder.SlotLookup slots = id -> (int) (id % 200);

        // block-state ids used by the synthetic tables
        long air = 0;
        long stone = 1;
        long waterBlock = 11;
        long lava = 12;
        long dirt = 25;

        // 1) the classic overworld column: air above, one rock layer, a cave, rock below
        long[] lut = {voxel(air, 0, 0), voxel(stone, 3, 1), voxel(waterBlock, 5, 2),
                voxel(lava, 7, 3), voxel(dirt, 9, 4)};
        short[] idx = new short[VOL];
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 32; y++) {
                    short slot;
                    if (y >= 26) slot = 0;                 // air
                    else if (y >= 20) slot = 1;             // rock
                    else if (y >= 18) slot = 0;             // cave
                    else slot = 4;                          // dirt
                    idx[(y << 10) | (z << 5) | x] = slot;
                }
            }
        }
        byte[] section = section(2, lut, idx);
        compare("overworld column", section, water, true, false, slots);

        // 2) surface exactly on the section ceiling (buried rule)
        Arrays.fill(idx, (short) 1);
        section = section(2, lut, idx);
        compare("solid to the ceiling", section, water, true, false, slots);

        // 3) water on top of rock
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 32; y++) {
                    int slot = y >= 24 ? 0 : (y >= 16 ? 2 : 1);
                    idx[(y << 10) | (z << 5) | x] = (short) slot;
                }
            }
        }
        section = section(2, lut, idx);
        compare("water over rock", section, water, true, false, slots);

        // 4) water all the way down (no floor)
        Arrays.fill(idx, (short) 2);
        section = section(2, lut, idx);
        compare("water to the bottom", section, water, true, false, slots);

        // 5) nether rule: solid cap above an opening
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                for (int y = 0; y < 32; y++) {
                    int slot = y >= 8 ? 1 : 0;              // rock roof, then open
                    idx[(y << 10) | (z << 5) | x] = (short) slot;
                }
            }
        }
        section = section(3, lut, idx);
        compare("nether roof then opening", section, water, false, true, slots);

        // 6) all air
        Arrays.fill(idx, (short) 0);
        section = section(2, lut, idx);
        compare("all air", section, water, true, false, slots);

        // 6b) the raw-voxel expansion must match the plain per-cell loop
        for (int i = 0; i < 20; i++) {
            long[] fuzzLut = {voxel(0, 0, 0), voxel(1 + i, i, 1), voxel(11, 2, 2)};
            short[] fuzzIdx = new short[VOL];
            for (int k = 0; k < VOL; k++) fuzzIdx[k] = (short) (k % 3);
            byte[] s = section(0, fuzzLut, fuzzIdx);
            long[] gotVox = SectionDecoder.voxels(s);
            long[] wantVox = referenceVoxels(s);
            checks++;
            if (!Arrays.equals(gotVox, wantVox)) fail("voxels " + i, "expansion differs");
        }

        // 7) fuzz: random tables and indices, both rule sets, decoded twice through the scratches
        Random rnd = new Random(20261202L);
        for (int round = 0; round < 400; round++) {
            int lutSize = 1 + rnd.nextInt(6);
            long[] fuzzLut = new long[lutSize];
            for (int i = 0; i < lutSize; i++) {
                fuzzLut[i] = voxel(1 + rnd.nextInt(40), rnd.nextInt(512), rnd.nextInt(6));
            }
            fuzzLut[0] = voxel(air, 0, 0);
            short[] fuzzIdx = new short[VOL];
            // build columns with a plausible vertical structure plus noise
            for (int z = 0; z < 32; z++) {
                for (int x = 0; x < 32; x++) {
                    int surface = rnd.nextInt(36) - 4;
                    for (int y = 0; y < 32; y++) {
                        int slot;
                        if (y > surface) slot = 0;
                        else if (y == surface) slot = 1 + rnd.nextInt(Math.max(1, lutSize - 1));
                        else slot = rnd.nextInt(10) == 0 ? 0 : 1 + rnd.nextInt(Math.max(1, lutSize - 1));
                        fuzzIdx[(y << 10) | (z << 5) | x] = (short) slot;
                    }
                }
            }
            int lvl = rnd.nextInt(4);
            byte[] s1 = section(lvl, fuzzLut, fuzzIdx);
            boolean buried = rnd.nextBoolean();
            boolean skip = rnd.nextBoolean();
            compare("fuzz round " + round, s1, water, buried, skip, slots);
            // same section twice: the second decode must not see stale scratch data
            compare("fuzz repeat " + round, s1, water, buried, skip, slots);
            // a different section between the two decodes
            byte[] s2 = section(rnd.nextInt(4), fuzzLut, fuzzIdx);
            compare("fuzz interleave " + round, s2, water, buried, skip, slots);
            compare("fuzz interleave back " + round, s1, water, buried, skip, slots);
        }

        System.out.println("checks=" + checks + " failures=" + failures);
        if (failures != 0) System.exit(1);
        System.out.println("OK");
    }

    private static void compare(String what, byte[] section, Set<Long> water, boolean buried,
                                boolean skip, SectionDecoder.SlotLookup slots) {
        long key = key(0, 2, 0, 0);
        SectionDecoder.Result gotResult = SectionDecoder.columns(key, section, water, buried, skip, slots);
        long[] got = gotResult == null ? null : gotResult.cols();
        long[] want = reference(key, section, water, buried, skip, slots);
        checks++;
        if (got == null || want == null) {
            if (got != want) fail(what, "null mismatch got=" + (got == null) + " want=" + (want == null));
            return;
        }
        for (int i = 0; i < got.length; i++) {
            if (got[i] != want[i]) {
                fail(what, "column " + i + " got=" + Long.toHexString(got[i])
                        + " want=" + Long.toHexString(want[i]));
                return;
            }
        }
    }

    private static void fail(String what, String detail) {
        failures++;
        if (failures <= 10) System.out.println("FAIL " + what + ": " + detail);
    }

    // ------------------------------------------------------------------ reference (original shape)

    /** The pre-optimisation implementation, kept verbatim as the specification. */
    private static long[] reference(long key, byte[] val, Set<Long> waterIds, boolean buriedRule,
                                    boolean skipCeiling, SectionDecoder.SlotLookup slots) {
        byte[] d;
        try {
            long sz = Zstd.getFrameContentSize(val);
            if (sz <= 0 || sz >= 50_000_000) return null;
            d = Zstd.decompress(val, (int) sz);
        } catch (Exception e) {
            return null;
        }
        if (d == null || d.length < 16 + VOL * 2) return null;
        ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        bb.getLong();
        long meta = bb.getLong();
        int lutSize = (int) (meta & 0xFFFF);
        int base = 16;
        int lutBase = base + VOL * 2;
        if (lutSize <= 0 || lutSize > (1 << 16) || lutBase + lutSize * 8L > d.length) return null;
        short[] idx = new short[VOL];
        for (int i = 0; i < VOL; i++) idx[i] = bb.getShort(base + i * 2);
        long[] lut = new long[lutSize];
        for (int i = 0; i < lutSize; i++) lut[i] = bb.getLong(lutBase + i * 8);

        int sy = (int) ((key << 4) >> 56);
        int scale = 1 << (int) ((key >>> 60) & 0xF);
        long[] cols = new long[1024];
        Arrays.fill(cols, Long.MIN_VALUE);
        for (int c = 0; c < 1024; c++) {
            int x = c & 31;
            int z = c >> 5;
            int topY = -1;
            boolean topFluid = false;
            int solidY = -1;
            long topVox = 0;
            boolean sawAir = false;
            for (int y = 31; y >= 0; y--) {
                int li = Short.toUnsignedInt(idx[(y << 10) | (z << 5) | x]);
                if (li >= lutSize) continue;
                long voxel = lut[li];
                if ((voxel & AIR_MASK) == 0) {
                    sawAir = true;
                    continue;
                }
                boolean fluid = waterIds.contains((voxel >>> 27) & BLOCK_MASK);
                if (skipCeiling && !sawAir) continue;
                if (topY < 0) {
                    topY = y;
                    topFluid = fluid;
                    topVox = voxel;
                }
                if (!fluid && y > solidY) solidY = y;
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
                int slot = slots.slotOf((topVox >>> 27) & BLOCK_MASK);
                out |= ((long) (slot & 0xFF)) << 40;
            }
            cols[c] = out;
        }
        return cols;
    }

    /** The original raw-voxel expansion, kept as the specification for {@link SectionDecoder#voxels}. */
    private static long[] referenceVoxels(byte[] val) {
        byte[] d;
        try {
            long sz = Zstd.getFrameContentSize(val);
            if (sz <= 0 || sz >= 50_000_000) return null;
            d = Zstd.decompress(val, (int) sz);
        } catch (Exception e) {
            return null;
        }
        if (d == null || d.length < 16 + VOL * 2) return null;
        ByteBuffer bb = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        bb.getLong();
        long meta = bb.getLong();
        int lutSize = (int) (meta & 0xFFFF);
        int base = 16;
        int lutBase = base + VOL * 2;
        if (lutSize <= 0 || lutSize > (1 << 16) || lutBase + lutSize * 8L > d.length) return null;
        long[] lut = new long[lutSize];
        for (int i = 0; i < lutSize; i++) lut[i] = bb.getLong(lutBase + i * 8);
        long[] out = new long[VOL];
        for (int i = 0; i < VOL; i++) {
            int li = Short.toUnsignedInt(bb.getShort(base + i * 2));
            out[i] = li < lutSize ? lut[li] : 0L;
        }
        return out;
    }

    // ------------------------------------------------------------------ synthetic section bytes

    private static byte[] section(int lvl, long[] lut, short[] idx) {
        int size = 16 + VOL * 2 + lut.length * 8;
        ByteBuffer bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        bb.putLong(0x1122334455667788L);
        bb.putLong(lut.length & 0xFFFFL);
        for (short s : idx) bb.putShort(s);
        for (long l : lut) bb.putLong(l);
        return Zstd.compress(bb.array(), 3);
    }

    private static long key(int lvl, int sy, int sx, int sz) {
        return ((long) (lvl & 0xF) << 60) | ((long) (sy & 0xFF) << 52)
                | ((long) (sz & 0xFFFFFF) << 28) | ((long) (sx & 0xFFFFFF) << 4);
    }

    /** Same bit layout the decoder consumes: blockId<<27 | biome<<47 | light<<56. */
    private static long voxel(long blockId, int biome, int light) {
        return ((blockId & BLOCK_MASK) << 27) | (((long) (biome & 0x1FF)) << 47)
                | (((long) (light & 0xFF)) << 56);
    }
}



