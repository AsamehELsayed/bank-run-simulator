package com.bankrun.treasury.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.ledger.AccountType;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class LiquidityCalculatorTests {

    static AssetClass cls(String code, AccountType t, String haircut, String discount, String cb, int hours, int rank) {
        return new AssetClass(code, t, new BigDecimal(haircut), new BigDecimal(discount),
                cb == null ? null : new BigDecimal(cb), hours, rank);
    }

    static final AssetClass CASH = cls("CASH", AccountType.CASH_RESERVE, "0.000000", "0.000000", null, 0, 1);
    static final AssetClass L1 = cls("HQLA_L1", AccountType.HQLA_L1, "0.000000", "0.000000", null, 2, 2);
    static final AssetClass L2A = cls("HQLA_L2A", AccountType.HQLA_L2A, "0.150000", "0.050000", null, 24, 3);
    static final AssetClass LOANS = cls("LOANS", AccountType.LOANS, "1.000000", "0.300000", "0.250000", 72, 5);
    static final BigDecimal PEN = new BigDecimal("0.010000");

    static LiquidityInput in(long cash, long l1, long l2a, long loans, long cbOut, long insured, long uninsured,
                             boolean cb, boolean failed) {
        return new LiquidityInput(cash, l1, l2a, loans, cbOut, insured, uninsured, cb, PEN, failed, CASH, L1, L2A, LOANS);
    }

    @Test
    void ex1ScenarioAAtCreation() {
        LiquidityFigures f = LiquidityCalculator.compute(in(1000, 2000, 4000, 10000, 0, 2500, 12500, true, false));
        assertThat(f.level1()).isEqualTo(3000);
        assertThat(f.level2aCounted()).isEqualTo(2000);
        assertThat(f.hqlaAfterHaircut()).isEqualTo(5000);
        assertThat(f.netOutflows30d()).isEqualTo(3250);
        assertThat(f.lcr().toPlainString()).isEqualTo("1.538461");
        assertThat(f.lcrCompliant()).isTrue();
        assertThat(f.survivalHours()).isEqualTo(720);
        assertThat(f.survivalCapped()).isTrue();
        assertThat(f.ladder()).extracting(LiquidityFigures.LadderStep::hour, LiquidityFigures.LadderStep::amount)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(0, 1000L + 7425L),
                        org.assertj.core.groups.Tuple.tuple(2, 2000L),
                        org.assertj.core.groups.Tuple.tuple(24, 3800L),
                        org.assertj.core.groups.Tuple.tuple(72, 0L));
    }

    @Test
    void ex2CbOffSurvives14Hours() {
        LiquidityFigures f = LiquidityCalculator.compute(in(100, 0, 1000, 20000, 0, 0, 20000, false, false));
        assertThat(f.hqlaAfterHaircut()).isEqualTo(166);
        assertThat(f.netOutflows30d()).isEqualTo(5000);
        assertThat(f.lcr().toPlainString()).isEqualTo("0.033200");
        assertThat(f.lcrCompliant()).isFalse();
        assertThat(f.survivalHours()).isEqualTo(14);
        assertThat(f.survivalCapped()).isFalse();
    }

    @Test
    void ex3CbOnLeverLiftsSurvivalToCap() {
        LiquidityFigures f = LiquidityCalculator.compute(in(100, 0, 1000, 20000, 0, 0, 20000, true, false));
        assertThat(f.ladder().get(0).amount()).isEqualTo(100L + 14851L);
        assertThat(f.lcr().toPlainString()).isEqualTo("0.033200");
        assertThat(f.survivalHours()).isEqualTo(720);
        assertThat(f.survivalCapped()).isTrue();
    }

    @Test
    void ex4SecondSegmentDecides() {
        LiquidityFigures f = LiquidityCalculator.compute(in(100, 1000, 0, 0, 0, 0, 7200, false, false));
        assertThat(f.netOutflows30d()).isEqualTo(1800);
        assertThat(f.hqlaAfterHaircut()).isEqualTo(1100);
        assertThat(f.lcr().toPlainString()).isEqualTo("0.611111");
        assertThat(f.survivalHours()).isEqualTo(366);
        assertThat(f.survivalCapped()).isFalse();
    }

    @Test
    void zeroOutflowsMeansUndefinedLcrAndCappedSurvival() {
        LiquidityFigures f = LiquidityCalculator.compute(in(0, 0, 0, 0, 0, 0, 0, true, false));
        assertThat(f.lcr()).isNull();
        assertThat(f.lcrCompliant()).isTrue();
        assertThat(f.survivalHours()).isEqualTo(720);
        assertThat(f.survivalCapped()).isTrue();
    }

    @Test
    void failedBankHasZeroSurvival() {
        LiquidityFigures f = LiquidityCalculator.compute(in(1000, 2000, 4000, 10000, 0, 2500, 12500, true, true));
        assertThat(f.survivalHours()).isZero();
        assertThat(f.survivalCapped()).isFalse();
        assertThat(f.lcr().toPlainString()).isEqualTo("1.538461");
    }

    @Test
    void lcrFloorsSoComplianceIsNeverOverstated() {
        // HQLA 1999, outflows 2000 -> 0.9995 exactly; floor at scale 6 stays 0.999500, not compliant
        LiquidityFigures f = LiquidityCalculator.compute(in(1999, 0, 0, 0, 0, 0, 8000, false, false));
        assertThat(f.netOutflows30d()).isEqualTo(2000);
        assertThat(f.lcr().toPlainString()).isEqualTo("0.999500");
        assertThat(f.lcrCompliant()).isFalse();
    }

    @Test
    void outflowsRoundUp() {
        // insured 1 -> ceil(0.05) = 1; uninsured 1 -> ceil(0.25) = 1
        LiquidityFigures f = LiquidityCalculator.compute(in(10, 0, 0, 0, 0, 1, 1, false, false));
        assertThat(f.netOutflows30d()).isEqualTo(2);
    }
}
