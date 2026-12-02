package com.voxymap;

import java.util.concurrent.atomic.LongAdder;

/**
 * Histogram of "tile entered the viewport -> first frame it was actually drawn" latencies.
 *
 * <p>Deliberately a separate class from {@link MapPerf}: {@code MapPerf.INSTANCE} is created by the
 * very first static initializer of that class, so anything it builds must not read later fields of
 * {@code MapPerf}. A nested class is fully initialized before its constructor runs, so the bucket
 * edges here can never be observed as null.</p>
 *
 * <p>Allocation-free on the hot path: one {@link LongAdder#increment()} per tile.</p>
 */
final class TileLatency {
    /** Bucket upper bounds in ms; the last bucket collects everything above the final edge. */
    private static final int[] EDGES_MS = {16, 33, 66, 133, 266, 533, 1066, 2133};

    private final LongAdder[] buckets = new LongAdder[EDGES_MS.length + 1];
    private final LongAdder count = new LongAdder();
    private volatile long maxMs;
    /** Value used by {@link #p50()} / {@link #p95()} for the open-ended last bucket. */
    static final long ABOVE_LAST_EDGE = 9999;

    TileLatency() {
        for (int i = 0; i < buckets.length; i++) buckets[i] = new LongAdder();
    }

    void record(long ms) {
        if (ms < 0) ms = 0;
        int b = 0;
        while (b < EDGES_MS.length && ms > EDGES_MS[b]) b++;
        buckets[b].increment();
        count.increment();
        if (ms > maxMs) maxMs = ms;
    }

    long count() {
        return count.sum();
    }

    long maxMs() {
        return maxMs;
    }

    long p50() {
        return quantile(0.50);
    }

    long p95() {
        return quantile(0.95);
    }

    /** Bucket upper bound at the given quantile (open-ended last bucket -> {@link #ABOVE_LAST_EDGE}). */
    long quantile(double q) {
        long total = count.sum();
        if (total == 0) return 0;
        long want = Math.max(1, (long) Math.ceil(total * q));
        long seen = 0;
        for (int i = 0; i < buckets.length; i++) {
            seen += buckets[i].sum();
            if (seen >= want) return i < EDGES_MS.length ? EDGES_MS[i] : ABOVE_LAST_EDGE;
        }
        return ABOVE_LAST_EDGE;
    }

    /** One-line summary for the debug panel; null while nothing was recorded. */
    String summary() {
        long n = count.sum();
        if (n == 0) return null;
        return "plat n" + n + " p50<=" + p50() + "ms p95<=" + p95() + "ms max=" + maxMs + "ms";
    }
}
