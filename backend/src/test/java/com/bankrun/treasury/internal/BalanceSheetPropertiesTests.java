package com.bankrun.treasury.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.ledger.AccountType;
import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.FailureReason;
import com.bankrun.treasury.internal.PlannedEntry.Leg;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.constraints.Size;

/**
 * Invariant 2 on the pure model: random balance sheets times random withdrawal sequences, applied to an in-memory
 * balance map exactly the way the executor will apply the planner's entries (natural signs: balance =
 * normalSign x sum of signed legs).
 */
class BalanceSheetPropertiesTests {

    private record Model(Map<AccountType, Long> totals, List<Long> deposits, BankStatus status) {}

    @Provide
    Arbitrary<List<Long>> depositList() {
        return Arbitraries.longs().between(1, 1_000_000).list().ofMinSize(1).ofMaxSize(5);
    }

    @Provide
    Arbitrary<Long> assetAmount() {
        return Arbitraries.longs().between(0, 1_000_000);
    }

    @Provide
    Arbitrary<List<Tuple.Tuple2<Integer, Integer>>> ops() {
        return Arbitraries.integers().between(0, 4)
                .flatMap(i -> Arbitraries.integers().between(1, 100).map(p -> Tuple.of(i, p)))
                .list().ofMaxSize(30);
    }

    private static long total(Map<AccountType, Long> m, AccountType t) {
        return m.getOrDefault(t, 0L);
    }

    private static long netEquity(Map<AccountType, Long> m) {
        return total(m, AccountType.EQUITY) - total(m, AccountType.FIRE_SALE_LOSS)
                - total(m, AccountType.CB_PENALTY_EXPENSE);
    }

    private static void assertInvariant2(Map<AccountType, Long> m, List<Long> deposits) {
        long assets = total(m, AccountType.CASH_RESERVE) + total(m, AccountType.HQLA_L1)
                + total(m, AccountType.HQLA_L2A) + total(m, AccountType.LOANS);
        long liabilities = total(m, AccountType.CUSTOMER_DEPOSIT) + total(m, AccountType.CB_BORROWING);
        assertThat(assets).isEqualTo(liabilities + netEquity(m));
        assertThat(deposits.stream().mapToLong(Long::longValue).sum()).isEqualTo(total(m, AccountType.CUSTOMER_DEPOSIT));
        for (AccountType t : AccountType.values()) {
            if (!t.allowNegative()) {
                assertThat(total(m, t)).as(t.name()).isGreaterThanOrEqualTo(0);
            }
        }
    }

    private static void applyLeg(Map<AccountType, Long> m, Leg leg) {
        m.merge(leg.account(), leg.account().normalSign() * leg.amountMinor(), Long::sum);
    }

    @Property(tries = 1000)
    void invariant2HoldsAfterEveryStep(@ForAll("assetAmount") long cash, @ForAll("assetAmount") long l1,
                                       @ForAll("assetAmount") long l2a, @ForAll("assetAmount") long loans,
                                       @ForAll("depositList") List<Long> depositsIn,
                                       @ForAll boolean cbEnabled,
                                       @ForAll("ops") List<Tuple.Tuple2<Integer, Integer>> ops) {
        long assets = cash + l1 + l2a + loans;
        long depositSum = depositsIn.stream().mapToLong(Long::longValue).sum();
        Assume.that(assets > depositSum);

        Map<AccountType, Long> m = new EnumMap<>(AccountType.class);
        m.put(AccountType.CASH_RESERVE, cash);
        m.put(AccountType.HQLA_L1, l1);
        m.put(AccountType.HQLA_L2A, l2a);
        m.put(AccountType.LOANS, loans);
        m.put(AccountType.CUSTOMER_DEPOSIT, depositSum);
        m.put(AccountType.EQUITY, assets - depositSum);
        List<Long> deposits = new ArrayList<>(depositsIn);
        BankStatus status = BankStatus.OPERATING;
        assertInvariant2(m, deposits);

        for (Tuple.Tuple2<Integer, Integer> op : ops) {
            int idx = op.get1() % deposits.size();
            long balance = deposits.get(idx);
            long amount = Math.max(1, balance * op.get2() / 100);
            Map<AccountType, Long> before = new EnumMap<>(m);
            List<Long> depositsBefore = new ArrayList<>(deposits);

            if (status == BankStatus.FAILED) {
                // rejected with BANK_FAILED: nothing changes
                assertThat(m).isEqualTo(before);
                continue;
            }
            if (amount > balance) {
                continue; // insufficient funds: rejected, nothing changes
            }
            long cash0 = total(m, AccountType.CASH_RESERVE);
            if (cash0 < amount) {
                WaterfallInput in = new WaterfallInput(amount - cash0, total(m, AccountType.HQLA_L1),
                        total(m, AccountType.HQLA_L2A), total(m, AccountType.LOANS),
                        total(m, AccountType.CB_BORROWING), cbEnabled, RoundingPolicy.rate("0.010000"),
                        RoundingPolicy.rate("0.000000"), RoundingPolicy.rate("0.050000"),
                        RoundingPolicy.rate("0.300000"), RoundingPolicy.rate("0.250000"));
                WaterfallPlan plan = WaterfallPlanner.plan(in);
                Optional<FailureReason> ill = BankLifecycle.assess(plan.covers(), 1);
                if (!plan.covers()) {
                    assertThat(ill).contains(FailureReason.ILLIQUID);
                    status = BankLifecycle.transition(status, FailureReason.ILLIQUID);
                    assertThat(m).isEqualTo(before); // ILLIQUID changes nothing
                    assertThat(deposits).isEqualTo(depositsBefore);
                    assertInvariant2(m, deposits);
                    continue;
                }
                for (PlannedEntry e : plan.entries()) {
                    e.legs().forEach(l -> applyLeg(m, l));
                    assertInvariant2(m, deposits);
                }
            }
            // withdrawal entry: CUSTOMER_DEPOSIT debit (+amount), CASH credit (-amount)
            m.merge(AccountType.CUSTOMER_DEPOSIT, -amount, Long::sum);
            m.merge(AccountType.CASH_RESERVE, -amount, Long::sum);
            deposits.set(idx, balance - amount);
            assertInvariant2(m, deposits);
            assertThat(total(m, AccountType.CASH_RESERVE)).isGreaterThanOrEqualTo(0);

            Optional<FailureReason> after = BankLifecycle.assess(true, netEquity(m));
            if (after.isPresent()) {
                assertThat(netEquity(m)).isLessThanOrEqualTo(0);
                status = BankLifecycle.transition(status, after.get());
            } else {
                assertThat(netEquity(m)).isPositive();
            }
        }
    }

    @Property(tries = 200)
    void failedBankStaysFailedForAnyTransition(@ForAll @Size(max = 5) List<Boolean> reasons) {
        BankStatus status = BankStatus.FAILED;
        for (boolean illiquid : reasons) {
            FailureReason r = illiquid ? FailureReason.ILLIQUID : FailureReason.INSOLVENT;
            try {
                status = BankLifecycle.transition(status, r);
                throw new AssertionError("FAILED must be terminal");
            } catch (IllegalStateException expected) {
                assertThat(status).isEqualTo(BankStatus.FAILED);
            }
        }
    }
}
