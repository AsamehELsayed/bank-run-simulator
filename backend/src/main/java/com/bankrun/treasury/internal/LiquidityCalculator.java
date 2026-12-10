package com.bankrun.treasury.internal;

import com.bankrun.treasury.internal.LiquidityFigures.LadderStep;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure LCR (simplified Basel III) and survival-horizon calculator. No clock, no I/O. Rounding follows
 * {@link RoundingPolicy}: FLOOR for liquidity the bank counts, CEILING for what it needs or owes.
 */
public final class LiquidityCalculator {

    private LiquidityCalculator() {}

    public static LiquidityFigures compute(LiquidityInput in) {
        // ---- LCR
        long level1 = Math.addExact(
                afterRate(in.cash(), in.cashClass().haircut()), afterRate(in.hqlaL1(), in.l1Class().haircut()));
        long l2aHaircut = afterRate(in.hqlaL2a(), in.l2aClass().haircut());
        long l2aCap = Math.multiplyExact(level1, 2L) / 3L; // floor(level1 * 2 / 3): Basel L2 <= 40% of HQLA
        long l2aCounted = Math.min(l2aHaircut, l2aCap);
        long hqla = Math.addExact(level1, l2aCounted);

        long outflows = Math.addExact(
                RoundingPolicy.ceilMinor(RoundingPolicy.times(in.insured(), TreasuryParameters.INSURED_RUNOFF)),
                RoundingPolicy.ceilMinor(RoundingPolicy.times(in.uninsured(), TreasuryParameters.UNINSURED_RUNOFF)));
        // inflows are 0 in this model, so net outflows = stressed outflows; CB borrowing (> 30d) adds 0.
        long netOutflows = outflows;
        BigDecimal lcr = RoundingPolicy.ratio(hqla, netOutflows);
        boolean compliant = lcr == null || lcr.compareTo(new BigDecimal("1.000000")) >= 0;

        // ---- survival ladder
        BigDecimal cbFactor = BigDecimal.ONE.subtract(in.loansClass().cbHaircut());
        long grossCapacity = Math.max(0L,
                RoundingPolicy.floorMinor(RoundingPolicy.times(in.loans(), cbFactor)) - in.cbOutstanding());
        long cbNet = 0L;
        long encumberedBase = in.cbOutstanding();
        if (in.cbEnabled()) {
            cbNet = BigDecimal.valueOf(grossCapacity)
                    .divide(BigDecimal.ONE.add(in.cbPenaltyRate()), 0, RoundingMode.FLOOR)
                    .longValueExact();
            encumberedBase = Math.addExact(in.cbOutstanding(), grossCapacity);
        }
        long encumberedLoans = encumberedBase == 0
                ? 0L
                : BigDecimal.valueOf(encumberedBase).divide(cbFactor, 0, RoundingMode.CEILING).longValueExact();
        long unencumbered = Math.max(0L, in.loans() - encumberedLoans);

        TreeMap<Integer, Long> steps = new TreeMap<>();
        steps.merge(0, 0L, Math::addExact);
        steps.merge(in.cashClass().liquidationHours(), proceeds(in.cash(), in.cashClass()), Math::addExact);
        steps.merge(0, cbNet, Math::addExact);
        steps.merge(in.l1Class().liquidationHours(), proceeds(in.hqlaL1(), in.l1Class()), Math::addExact);
        steps.merge(in.l2aClass().liquidationHours(), proceeds(in.hqlaL2a(), in.l2aClass()), Math::addExact);
        steps.merge(in.loansClass().liquidationHours(), proceeds(unencumbered, in.loansClass()), Math::addExact);

        List<LadderStep> ladder = new ArrayList<>();
        for (Map.Entry<Integer, Long> e : steps.entrySet()) {
            ladder.add(new LadderStep(e.getKey(), e.getValue()));
        }

        int hours;
        boolean capped;
        int horizon = TreasuryParameters.STRESS_HORIZON_HOURS;
        if (in.failed()) {
            hours = 0;
            capped = false;
        } else {
            long perHour = netOutflows == 0 ? 0L : Math.ceilDiv(netOutflows, (long) horizon);
            if (perHour == 0) {
                hours = horizon;
                capped = true;
            } else {
                long h = survivalHours(ladder, perHour);
                if (h >= horizon) {
                    hours = horizon;
                    capped = true;
                } else {
                    hours = (int) h;
                    capped = false;
                }
            }
        }
        return new LiquidityFigures(hqla, level1, l2aCounted, netOutflows, lcr, compliant, hours, capped,
                List.copyOf(ladder));
    }

    /** Walks segments [s_k, s_{k+1}); the first one where the cumulative outflow overtakes liquidity decides. */
    private static long survivalHours(List<LadderStep> ladder, long perHour) {
        long available = 0L;
        for (int k = 0; k < ladder.size(); k++) {
            available = Math.addExact(available, ladder.get(k).amount());
            long f = Math.floorDiv(available, perHour) + 1; // first hour h with perHour * h > available
            boolean last = k == ladder.size() - 1;
            if (last || f < ladder.get(k + 1).hour()) {
                return f - 1;
            }
        }
        throw new IllegalStateException("empty ladder");
    }

    /** FLOOR of amount x (1 - haircut): what the bank may count as liquid. */
    private static long afterRate(long amount, BigDecimal rate) {
        return RoundingPolicy.floorMinor(RoundingPolicy.times(amount, BigDecimal.ONE.subtract(rate)));
    }

    /** FLOOR of sale proceeds: amount x (1 - fire-sale discount). */
    private static long proceeds(long amount, AssetClass cls) {
        return afterRate(amount, cls.fireSaleDiscount());
    }
}
