package com.bankrun.treasury.internal;

import static com.bankrun.ledger.AccountType.CASH_RESERVE;
import static com.bankrun.ledger.AccountType.CB_BORROWING;
import static com.bankrun.ledger.AccountType.CB_PENALTY_EXPENSE;
import static com.bankrun.ledger.AccountType.FIRE_SALE_LOSS;
import static com.bankrun.ledger.AccountType.HQLA_L1;
import static com.bankrun.ledger.AccountType.HQLA_L2A;
import static com.bankrun.ledger.AccountType.LOANS;
import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.EntryKind;
import com.bankrun.treasury.internal.PlannedEntry.Leg;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Exact hand-computed vectors from the M2 plan (Scenarios A, B, E and planner edge cases). */
class WaterfallPlannerTests {

    private static WaterfallInput in(long need, long l1, long l2a, long loans, long cbOut, boolean cb) {
        return new WaterfallInput(need, l1, l2a, loans, cbOut, cb, RoundingPolicy.rate("0.010000"),
                RoundingPolicy.rate("0.000000"), RoundingPolicy.rate("0.050000"), RoundingPolicy.rate("0.300000"),
                RoundingPolicy.rate("0.250000"));
    }

    private static Leg leg(AccountType t, long amount) {
        return new Leg(t, amount);
    }

    private static void assertEntry(PlannedEntry e, EntryKind kind, String suffix, Leg... legs) {
        assertThat(e.kind()).isEqualTo(kind);
        assertThat(e.keySuffix()).isEqualTo(suffix);
        assertThat(e.legs()).containsExactly(legs);
    }

    @Test
    void scenarioA_W1_l1ThenL2aThenCb() {
        WaterfallPlan p = WaterfallPlanner.plan(in(8000, 2000, 4000, 10000, 0, true));
        assertThat(p.entries()).hasSize(3);
        assertEntry(p.entries().get(0), EntryKind.ASSET_SALE, ":l1", leg(CASH_RESERVE, 2000), leg(HQLA_L1, -2000));
        assertEntry(p.entries().get(1), EntryKind.ASSET_SALE, ":l2a",
                leg(CASH_RESERVE, 3800), leg(FIRE_SALE_LOSS, 200), leg(HQLA_L2A, -4000));
        assertEntry(p.entries().get(2), EntryKind.CB_LOAN, ":cb",
                leg(CASH_RESERVE, 2200), leg(CB_PENALTY_EXPENSE, 22), leg(CB_BORROWING, -2222));
        assertThat(p.raisedMinor()).isEqualTo(8000);
        assertThat(p.remainingMinor()).isZero();
        assertThat(p.covers()).isTrue();
        assertThat(p.realizedLossMinor()).isEqualTo(200);
        assertThat(p.cbOutstandingAfterMinor()).isEqualTo(2222);
    }

    @Test
    void scenarioA_W2_cbOnly() {
        WaterfallPlan p = WaterfallPlanner.plan(in(4500, 0, 0, 10000, 2222, true));
        assertThat(p.entries()).hasSize(1);
        assertEntry(p.entries().get(0), EntryKind.CB_LOAN, ":cb",
                leg(CASH_RESERVE, 4500), leg(CB_PENALTY_EXPENSE, 45), leg(CB_BORROWING, -4545));
        assertThat(p.raisedMinor()).isEqualTo(4500);
        assertThat(p.remainingMinor()).isZero();
        assertThat(p.realizedLossMinor()).isZero();
        assertThat(p.cbOutstandingAfterMinor()).isEqualTo(6767);
    }

    @Test
    void scenarioA_W3_cbCapacityExhaustedAndNothingUnencumbered() {
        WaterfallPlan p = WaterfallPlanner.plan(in(1000, 0, 0, 10000, 6767, true));
        assertThat(p.entries()).hasSize(1);
        assertEntry(p.entries().get(0), EntryKind.CB_LOAN, ":cb",
                leg(CASH_RESERVE, 725), leg(CB_PENALTY_EXPENSE, 8), leg(CB_BORROWING, -733));
        assertThat(p.raisedMinor()).isEqualTo(725);
        assertThat(p.remainingMinor()).isEqualTo(275);
        assertThat(p.covers()).isFalse();
        assertThat(p.realizedLossMinor()).isZero();
        assertThat(p.cbOutstandingAfterMinor()).isEqualTo(7500);
    }

    @Test
    void scenarioB_W1_cbOffEndsWithFireSale() {
        WaterfallPlan p = WaterfallPlanner.plan(in(8000, 2000, 4000, 10000, 0, false));
        assertThat(p.entries()).hasSize(3);
        assertEntry(p.entries().get(0), EntryKind.ASSET_SALE, ":l1", leg(CASH_RESERVE, 2000), leg(HQLA_L1, -2000));
        assertEntry(p.entries().get(1), EntryKind.ASSET_SALE, ":l2a",
                leg(CASH_RESERVE, 3800), leg(FIRE_SALE_LOSS, 200), leg(HQLA_L2A, -4000));
        assertEntry(p.entries().get(2), EntryKind.FIRE_SALE, ":fire",
                leg(CASH_RESERVE, 2200), leg(FIRE_SALE_LOSS, 943), leg(LOANS, -3143));
        assertThat(p.raisedMinor()).isEqualTo(8000);
        assertThat(p.remainingMinor()).isZero();
        assertThat(p.realizedLossMinor()).isEqualTo(1143);
        assertThat(p.cbOutstandingAfterMinor()).isZero();
    }

    @Test
    void scenarioE_l1OnlyPartialSale() {
        WaterfallPlan p = WaterfallPlanner.plan(in(500, 2000, 0, 0, 0, true));
        assertThat(p.entries()).hasSize(1);
        assertEntry(p.entries().get(0), EntryKind.ASSET_SALE, ":l1", leg(CASH_RESERVE, 500), leg(HQLA_L1, -500));
        assertThat(p.raisedMinor()).isEqualTo(500);
        assertThat(p.remainingMinor()).isZero();
        assertThat(p.realizedLossMinor()).isZero();
    }

    @Test
    void zeroNeedPlansNothing() {
        WaterfallPlan p = WaterfallPlanner.plan(in(0, 2000, 4000, 10000, 0, true));
        assertThat(p.entries()).isEmpty();
        assertThat(p.covers()).isTrue();
        assertThat(p.raisedMinor()).isZero();
    }

    @Test
    void l2aStepAloneRoundsBookUpAndProceedsDown() {
        // r = 6000, k = 0.95: ceil(6315.79) = 6316 wanted, only 4000 available -> capped
        WaterfallPlan p = WaterfallPlanner.plan(in(6000, 0, 4000, 0, 0, false));
        assertEntry(p.entries().get(0), EntryKind.ASSET_SALE, ":l2a",
                leg(CASH_RESERVE, 3800), leg(FIRE_SALE_LOSS, 200), leg(HQLA_L2A, -4000));
        assertThat(p.remainingMinor()).isEqualTo(2200);
        // uncapped: r = 1900, ceil(2000) = 2000, p = floor(1900.0) = 1900, loss 100
        WaterfallPlan q = WaterfallPlanner.plan(in(1900, 0, 4000, 0, 0, false));
        assertEntry(q.entries().get(0), EntryKind.ASSET_SALE, ":l2a",
                leg(CASH_RESERVE, 1900), leg(FIRE_SALE_LOSS, 100), leg(HQLA_L2A, -2000));
        assertThat(q.covers()).isTrue();
    }

    @Test
    void cbDisabledNeverBorrows() {
        WaterfallPlan p = WaterfallPlanner.plan(in(500, 0, 0, 10000, 0, false));
        assertThat(p.entries()).extracting(PlannedEntry::kind).doesNotContain(EntryKind.CB_LOAN);
        assertThat(p.entries()).extracting(PlannedEntry::kind).containsExactly(EntryKind.FIRE_SALE);
    }

    @Test
    void cbFeeLegOmittedWhenFeeIsZero() {
        WaterfallInput noFee = new WaterfallInput(100, 0, 0, 10000, 0, true, RoundingPolicy.rate("0.000000"),
                RoundingPolicy.rate("0.000000"), RoundingPolicy.rate("0.050000"), RoundingPolicy.rate("0.300000"),
                RoundingPolicy.rate("0.250000"));
        WaterfallPlan p = WaterfallPlanner.plan(noFee);
        assertEntry(p.entries().get(0), EntryKind.CB_LOAN, ":cb", leg(CASH_RESERVE, 100), leg(CB_BORROWING, -100));
    }

    @Test
    void edge_needOneAgainstOneUnitOfLoans_cashLegOmitted() {
        WaterfallPlan p = WaterfallPlanner.plan(in(1, 0, 0, 1, 0, false));
        assertThat(p.entries()).hasSize(1);
        assertEntry(p.entries().get(0), EntryKind.FIRE_SALE, ":fire", leg(FIRE_SALE_LOSS, 1), leg(LOANS, -1));
        assertThat(p.raisedMinor()).isZero();
        assertThat(p.remainingMinor()).isEqualTo(1);
        assertThat(p.covers()).isFalse();
        assertThat(p.realizedLossMinor()).isEqualTo(1);
    }

    @Test
    void edge_needOneAgainstTenLoans_sellsTwo() {
        WaterfallPlan p = WaterfallPlanner.plan(in(1, 0, 0, 10, 0, false));
        assertEntry(p.entries().get(0), EntryKind.FIRE_SALE, ":fire",
                leg(CASH_RESERVE, 1), leg(FIRE_SALE_LOSS, 1), leg(LOANS, -2));
        assertThat(p.raisedMinor()).isEqualTo(1);
        assertThat(p.covers()).isTrue();
        assertThat(p.realizedLossMinor()).isEqualTo(1);
    }

    @Test
    void edge_cbCapacity101NeedFiveHundred_drawsHundredWithFeeOne() {
        // loans 135 -> floor(135 * 0.75) = 101 capacity; x = floor(101 / 1.01) = 100, fee = ceil(1.00) = 1
        WaterfallPlan p = WaterfallPlanner.plan(in(500, 0, 0, 135, 0, true));
        assertEntry(p.entries().get(0), EntryKind.CB_LOAN, ":cb",
                leg(CASH_RESERVE, 100), leg(CB_PENALTY_EXPENSE, 1), leg(CB_BORROWING, -101));
        assertThat(p.cbOutstandingAfterMinor()).isEqualTo(101);
        // encumbered = ceil(101 / 0.75) = 135 -> nothing left to fire-sale
        assertThat(p.entries()).hasSize(1);
        assertThat(p.remainingMinor()).isEqualTo(400);
        assertThat(p.covers()).isFalse();
    }

    @Test
    void existingCbDebtEncumbersLoansEvenWhenFacilityIsSwitchedOff() {
        // cbOut 7500 encumbers all 10000 of loans, so there is nothing to fire-sale.
        WaterfallPlan p = WaterfallPlanner.plan(in(100, 0, 0, 10000, 7500, false));
        assertThat(p.entries()).isEmpty();
        assertThat(p.remainingMinor()).isEqualTo(100);
    }

    @Test
    void entriesNeverContainZeroLegsAndAlwaysBalance() {
        WaterfallPlan p = WaterfallPlanner.plan(in(8000, 2000, 4000, 10000, 0, true));
        for (PlannedEntry e : p.entries()) {
            assertThat(e.legs()).allMatch(l -> l.amountMinor() != 0);
            assertThat(e.legs().stream().mapToLong(Leg::amountMinor).sum()).isZero();
        }
        assertThat(List.of(p.entries().get(0).keySuffix(), p.entries().get(1).keySuffix(),
                p.entries().get(2).keySuffix())).containsExactly(":l1", ":l2a", ":cb");
    }
}
