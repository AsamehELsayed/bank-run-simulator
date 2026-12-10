package com.bankrun.treasury.internal;

import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.EntryKind;
import com.bankrun.treasury.internal.PlannedEntry.Leg;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure liquidity waterfall: L1 sale, then L2A sale, then CB facility, then fire sale of unencumbered loans.
 * All rate maths goes through {@link RoundingPolicy} (CEILING for what the bank needs or owes, FLOOR for what it
 * gets). No I/O, no clock, no randomness.
 */
public final class WaterfallPlanner {

    private WaterfallPlanner() {}

    public static WaterfallPlan plan(WaterfallInput in) {
        List<PlannedEntry> entries = new ArrayList<>();
        long r = in.need();
        long raised = 0;
        long loss = 0;
        long cbOut = in.cbOutstanding();

        // Step 1: HQLA L1
        if (r > 0) {
            SaleResult s = sale(r, in.hqlaL1(), in.l1Discount());
            if (s.book > 0) {
                entries.add(saleEntry(EntryKind.ASSET_SALE, ":l1", AccountType.HQLA_L1, s));
                r = Math.subtractExact(r, Math.min(r, s.proceeds));
                raised = Math.addExact(raised, s.proceeds);
                loss = Math.addExact(loss, s.loss);
            }
        }
        // Step 2: HQLA L2A
        if (r > 0) {
            SaleResult s = sale(r, in.hqlaL2a(), in.l2aDiscount());
            if (s.book > 0) {
                entries.add(saleEntry(EntryKind.ASSET_SALE, ":l2a", AccountType.HQLA_L2A, s));
                r = Math.subtractExact(r, Math.min(r, s.proceeds));
                raised = Math.addExact(raised, s.proceeds);
                loss = Math.addExact(loss, s.loss);
            }
        }
        // Step 3: central-bank facility against loans
        if (r > 0 && in.cbEnabled()) {
            BigDecimal collateralFactor = BigDecimal.ONE.subtract(in.loansCbHaircut());
            long capacity = Math.max(0L,
                    Math.subtractExact(RoundingPolicy.floorMinor(RoundingPolicy.times(in.loans(), collateralFactor)), cbOut));
            long x;
            if (Math.addExact(r, fee(r, in.cbPenaltyRate())) <= capacity) {
                x = r;
            } else {
                x = RoundingPolicy.floorMinor(BigDecimal.valueOf(capacity)
                        .divide(BigDecimal.ONE.add(in.cbPenaltyRate()), 0, RoundingMode.FLOOR));
            }
            if (x > 0) {
                long fee = fee(x, in.cbPenaltyRate());
                long owed = Math.addExact(x, fee);
                List<Leg> legs = new ArrayList<>();
                legs.add(new Leg(AccountType.CASH_RESERVE, x));
                if (fee > 0) {
                    legs.add(new Leg(AccountType.CB_PENALTY_EXPENSE, fee));
                }
                legs.add(new Leg(AccountType.CB_BORROWING, -owed));
                entries.add(new PlannedEntry(EntryKind.CB_LOAN, ":cb", legs));
                r -= x;
                raised = Math.addExact(raised, x);
                cbOut = Math.addExact(cbOut, owed);
            }
        }
        // Step 4: fire sale of unencumbered loans
        if (r > 0) {
            BigDecimal collateralFactor = BigDecimal.ONE.subtract(in.loansCbHaircut());
            long encumbered = cbOut == 0 ? 0L
                    : RoundingPolicy.ceilMinor(
                            BigDecimal.valueOf(cbOut).divide(collateralFactor, 0, RoundingMode.CEILING));
            long avail = Math.max(0L, Math.subtractExact(in.loans(), encumbered));
            SaleResult s = sale(r, avail, in.loansDiscount());
            if (s.book > 0) {
                entries.add(saleEntry(EntryKind.FIRE_SALE, ":fire", AccountType.LOANS, s));
                r = Math.subtractExact(r, Math.min(r, s.proceeds));
                raised = Math.addExact(raised, s.proceeds);
                loss = Math.addExact(loss, s.loss);
            }
        }
        return new WaterfallPlan(entries, raised, r, loss, cbOut);
    }

    private static long fee(long x, BigDecimal penalty) {
        return RoundingPolicy.ceilMinor(RoundingPolicy.times(x, penalty));
    }

    /** b = min(avail, ceil(r / k)); p = floor(b k); loss = b - p. */
    private static SaleResult sale(long r, long avail, BigDecimal discount) {
        if (avail <= 0) {
            return new SaleResult(0, 0, 0);
        }
        BigDecimal k = BigDecimal.ONE.subtract(discount);
        long wanted = RoundingPolicy.ceilMinor(BigDecimal.valueOf(r).divide(k, 0, RoundingMode.CEILING));
        long book = Math.min(avail, wanted);
        long proceeds = RoundingPolicy.floorMinor(RoundingPolicy.times(book, k));
        return new SaleResult(book, proceeds, book - proceeds);
    }

    private static PlannedEntry saleEntry(EntryKind kind, String suffix, AccountType asset, SaleResult s) {
        List<Leg> legs = new ArrayList<>();
        if (s.proceeds > 0) {
            legs.add(new Leg(AccountType.CASH_RESERVE, s.proceeds));
        }
        if (s.loss > 0) {
            legs.add(new Leg(AccountType.FIRE_SALE_LOSS, s.loss));
        }
        legs.add(new Leg(asset, -s.book));
        return new PlannedEntry(kind, suffix, legs);
    }

    private record SaleResult(long book, long proceeds, long loss) {}
}
