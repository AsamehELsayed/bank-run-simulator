package com.bankrun.treasury.internal;

import java.math.BigDecimal;

/**
 * Everything the pure planner needs. Amounts are minor units &gt;= 0; rates are in [0, 1) at scale 6.
 *
 * @param need           cash still missing in the reserve (withdrawal amount minus cash), &gt;= 0
 * @param cbOutstanding  CB_BORROWING balance before this plan (principal plus booked fees)
 * @param cbPenaltyRate  flat fee per drawdown
 * @param loansCbHaircut central-bank haircut on LOANS collateral
 */
public record WaterfallInput(
        long need,
        long hqlaL1,
        long hqlaL2a,
        long loans,
        long cbOutstanding,
        boolean cbEnabled,
        BigDecimal cbPenaltyRate,
        BigDecimal l1Discount,
        BigDecimal l2aDiscount,
        BigDecimal loansDiscount,
        BigDecimal loansCbHaircut) {

    public WaterfallInput {
        if (need < 0 || hqlaL1 < 0 || hqlaL2a < 0 || loans < 0 || cbOutstanding < 0) {
            throw new IllegalArgumentException("amounts must be >= 0");
        }
        requireRate(cbPenaltyRate, "cbPenaltyRate");
        requireRate(l1Discount, "l1Discount");
        requireRate(l2aDiscount, "l2aDiscount");
        requireRate(loansDiscount, "loansDiscount");
        requireRate(loansCbHaircut, "loansCbHaircut");
    }

    private static void requireRate(BigDecimal rate, String name) {
        if (rate == null || rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException(name + " must be in [0, 1)");
        }
    }
}
