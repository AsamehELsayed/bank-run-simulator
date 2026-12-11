package com.bankrun.simulation.internal.engine;

import java.util.SplittableRandom;

/** Pure seeded generator of synthetic customers, mix {@code DEFAULT} (D8). All balances are minor units. */
public final class CustomerGenerator {

    public static final int MAX_CUSTOMERS = 1_000_000;

    private static final long SEGMENT_SCALE = 1_000_000L;
    private static final long RETAIL_BELOW = 900_000L;
    private static final long SME_BELOW = 980_000L;

    private static final long BUCKETS = 100L;
    private static final long RETAIL_SMALL_BELOW = 60L;
    private static final long RETAIL_MEDIUM_BELOW = 90L;

    private CustomerGenerator() {
    }

    /**
     * Generates {@code n} customers, consuming {@code gen} sequentially with exactly 4 bounded draws per customer
     * (segment, bucket, balance, degree), whatever the segment. So the first k customers do not depend on n.
     */
    public static GeneratedCustomers generate(SplittableRandom gen, int n) {
        if (n < 1 || n > MAX_CUSTOMERS) {
            throw new IllegalArgumentException("Customer count must be 1.." + MAX_CUSTOMERS + ": " + n);
        }
        byte[] segments = new byte[n];
        long[] opening = new long[n];
        int[] degrees = new int[n];
        long total = 0L;
        for (int i = 0; i < n; i++) {
            long r = gen.nextLong(SEGMENT_SCALE);
            Segment segment = r < RETAIL_BELOW ? Segment.RETAIL : r < SME_BELOW ? Segment.SME : Segment.CORPORATE;
            long bucket = gen.nextLong(BUCKETS);
            long balance = switch (segment) {
                case RETAIL -> bucket < RETAIL_SMALL_BELOW ? between(gen, 10_000L, 500_000L)
                        : bucket < RETAIL_MEDIUM_BELOW ? between(gen, 500_001L, 5_000_000L)
                        : between(gen, 5_000_001L, 30_000_000L);
                case SME -> between(gen, 5_000_000L, 200_000_000L);
                case CORPORATE -> between(gen, 100_000_000L, 2_000_000_000L);
            };
            long degree = switch (segment) {
                case RETAIL -> between(gen, 1L, 10L);
                case SME -> between(gen, 3L, 20L);
                case CORPORATE -> between(gen, 10L, 50L);
            };
            segments[i] = segment.code();
            opening[i] = balance;
            degrees[i] = Math.toIntExact(degree);
            total = Math.addExact(total, balance);
        }
        return new GeneratedCustomers(segments, opening, degrees, total);
    }

    /** One draw in the closed range {@code [lo, hi]}. */
    private static long between(SplittableRandom gen, long lo, long hi) {
        return lo + gen.nextLong(hi - lo + 1);
    }
}
