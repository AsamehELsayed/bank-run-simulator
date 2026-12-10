package com.bankrun.treasury.internal;

import java.math.BigDecimal;
import java.util.List;

/**
 * Result of {@link LiquidityCalculator#compute}.
 *
 * @param lcr    scale 6, FLOOR; null when net outflows are 0 (undefined)
 * @param ladder liquidity steps sorted by hour (amounts for debugging; hours with the same value are merged)
 */
public record LiquidityFigures(
        long hqlaAfterHaircut,
        long level1,
        long level2aCounted,
        long netOutflows30d,
        BigDecimal lcr,
        boolean lcrCompliant,
        int survivalHours,
        boolean survivalCapped,
        List<LadderStep> ladder) {

    /** Liquidity that becomes available at {@code hour}. */
    public record LadderStep(int hour, long amount) {}
}
