package com.bankrun.treasury.internal;

import java.math.BigDecimal;

/**
 * Inputs of the pure LCR / survival-horizon calculation. All amounts are minor units (>= 0).
 *
 * @param insured   deposits covered by deposit insurance (sum of min(balance, cap) per account)
 * @param uninsured deposits above the cap
 */
public record LiquidityInput(
        long cash,
        long hqlaL1,
        long hqlaL2a,
        long loans,
        long cbOutstanding,
        long insured,
        long uninsured,
        boolean cbEnabled,
        BigDecimal cbPenaltyRate,
        boolean failed,
        AssetClass cashClass,
        AssetClass l1Class,
        AssetClass l2aClass,
        AssetClass loansClass) {

    public LiquidityInput {
        if (cash < 0 || hqlaL1 < 0 || hqlaL2a < 0 || loans < 0 || cbOutstanding < 0 || insured < 0 || uninsured < 0) {
            throw new IllegalArgumentException("amounts must be >= 0");
        }
        if (cbPenaltyRate == null || cbPenaltyRate.signum() < 0) {
            throw new IllegalArgumentException("cbPenaltyRate must be >= 0");
        }
        if (cashClass == null || l1Class == null || l2aClass == null || loansClass == null) {
            throw new IllegalArgumentException("asset classes are required");
        }
        if (loansClass.cbHaircut() == null) {
            throw new IllegalArgumentException("loans class needs a cbHaircut");
        }
    }
}
