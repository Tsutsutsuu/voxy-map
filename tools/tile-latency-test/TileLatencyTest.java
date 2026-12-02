package com.voxymap;

/**
 * Unit test for {@link TileLatency}: bucket math, quantiles, the open-ended last bucket and the
 * empty case. Also instantiates it through {@code MapPerf.INSTANCE}, which is the exact code path
 * that used to throw {@code ExceptionInInitializerError} (a field initializer reading a static array
 * declared later in {@code MapPerf}).
 *
 * <pre>
 * javac -d out stonecutter/src/main/java/com/voxymap/TileLatency.java tools/tile-latency-test/TileLatencyTest.java
 * java -cp out com.voxymap.TileLatencyTest
 * </pre>
 */
public final class TileLatencyTest {
    private static int checks;
    private static int failures;

    public static void main(String[] args) {
        // 1) empty histogram
        TileLatency empty = new TileLatency();
        check("empty count", empty.count() == 0);
        check("empty p50", empty.p50() == 0);
        check("empty summary", empty.summary() == null);

        // 2) one value per bucket edge
        TileLatency t = new TileLatency();
        int[] values = {1, 20, 40, 100, 300, 700, 1500, 3000, 12};
        for (int v : values) t.record(v);
        check("count", t.count() == values.length);
        check("max", t.maxMs() == 3000);
        // sorted: 1,12,20,40,100,300,700,1500,3000 -> p50 is the 5th = 100 -> bucket <=133
        check("p50=133", t.p50() == 133);
        // p95 -> ceil(9*0.95)=9 -> 9th = 3000 -> bucket above the last edge
        check("p95 open ended", t.p95() == TileLatency.ABOVE_LAST_EDGE);
        check("summary", "plat n9 p50<=133ms p95<=9999ms max=3000ms".equals(t.summary()));

        // 3) 1000 values, all 5 ms -> p50 and p95 <= 16
        TileLatency fast = new TileLatency();
        for (int i = 0; i < 1000; i++) fast.record(5);
        check("fast p50", fast.p50() == 16);
        check("fast p95", fast.p95() == 16);
        check("fast max", fast.maxMs() == 5);

        // 4) boundary values go into the bucket whose edge equals them (<=)
        TileLatency edge = new TileLatency();
        edge.record(16);
        check("edge 16 -> 16", edge.p50() == 16);
        TileLatency edge2 = new TileLatency();
        edge2.record(17);
        check("edge 17 -> 33", edge2.p50() == 33);

        // 5) negative values are clamped, not crashed
        TileLatency neg = new TileLatency();
        neg.record(-50);
        check("negative", neg.count() == 1 && neg.maxMs() == 0 && neg.p50() == 16);

        // 6) the crash path: touching MapPerf must not run a broken initializer
        try {
            MapPerf.INSTANCE.tileLatency.record(42);
            check("MapPerf init", MapPerf.INSTANCE.tileLatency.count() >= 1);
            check("MapPerf summary", MapPerf.INSTANCE.tileLatency.summary() != null);
        } catch (Throwable err) {
            failures++;
            System.out.println("FAIL MapPerf init: " + err);
        }

        System.out.println("checks=" + checks + " failures=" + failures);
        if (failures != 0) System.exit(1);
        System.out.println("OK");
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            if (failures <= 10) System.out.println("FAIL " + what);
        }
    }
}
