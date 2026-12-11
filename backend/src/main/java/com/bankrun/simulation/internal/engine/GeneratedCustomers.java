package com.bankrun.simulation.internal.engine;

/**
 * Synthetic customers as a structure of arrays indexed by ordinal.
 *
 * <p>The arrays are not copied (100k+ elements, read in hot loops): treat them as read-only.
 *
 * @param segment {@link Segment#code()} per customer
 * @param opening opening balance in minor units
 * @param degree  network degree
 * @param total   exact sum of {@code opening}
 */
public record GeneratedCustomers(byte[] segment, long[] opening, int[] degree, long total) {

    public GeneratedCustomers {
        if (segment.length != opening.length || degree.length != opening.length) {
            throw new IllegalArgumentException("Customer arrays must have the same length");
        }
    }

    public int size() {
        return opening.length;
    }
}
