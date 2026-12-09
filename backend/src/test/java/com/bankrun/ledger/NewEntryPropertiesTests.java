package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.common.Money;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class NewEntryPropertiesTests {

    private static final long LIMIT = 1_000_000_000_000L;

    /** n-1 random non-zero amounts plus one non-zero balancing amount. */
    @Provide
    Arbitrary<List<Long>> balancedAmounts() {
        Arbitrary<Long> nonZero = Arbitraries.longs().between(-LIMIT, LIMIT).filter(v -> v != 0L);
        return nonZero.list().ofMinSize(1).ofMaxSize(8)
                .filter(l -> l.stream().mapToLong(Long::longValue).sum() != 0L)
                .map(l -> {
                    List<Long> all = new ArrayList<>(l);
                    all.add(-l.stream().mapToLong(Long::longValue).sum());
                    return all;
                });
    }

    private static List<NewPosting> postings(List<Long> amounts, String currency) {
        List<NewPosting> out = new ArrayList<>();
        for (int i = 0; i < amounts.size(); i++) {
            out.add(new NewPosting(i + 1L, Money.of(amounts.get(i), currency)));
        }
        return out;
    }

    private static NewEntry build(List<NewPosting> postings) {
        return new NewEntry(1L, EntryKind.DEPOSIT, "key-1", "prop", postings, null, null);
    }

    @Property
    void balancedListsConstructAndSumToZero(@ForAll("balancedAmounts") List<Long> amounts) {
        NewEntry e = build(postings(amounts, "EGP"));
        long sum = e.postings().stream().mapToLong(p -> p.amount().amountMinor()).sum();
        assertThat(sum).isZero();
        assertThat(e.postings()).hasSize(amounts.size());
    }

    @Property
    void perturbingOneAmountAlwaysFails(@ForAll("balancedAmounts") List<Long> amounts,
                                        @ForAll("deltas") long delta,
                                        @ForAll int indexSeed) {
        int idx = Math.floorMod(indexSeed, amounts.size());
        List<Long> perturbed = new ArrayList<>(amounts);
        perturbed.set(idx, amounts.get(idx) + delta);
        // keep the perturbed amount non-zero so only the balance rule can fire
        if (perturbed.get(idx) == 0L) {
            return;
        }
        assertThatThrownBy(() -> build(postings(perturbed, "EGP"))).isInstanceOf(InvalidEntryException.class);
    }

    @Provide
    Arbitrary<Long> deltas() {
        return Arbitraries.longs().between(-LIMIT, LIMIT).filter(v -> v != 0L);
    }

    @Property
    void mixingCurrenciesAlwaysFails(@ForAll("balancedAmounts") List<Long> amounts, @ForAll int indexSeed) {
        List<NewPosting> ps = postings(amounts, "EGP");
        int idx = Math.floorMod(indexSeed, ps.size());
        ps.set(idx, new NewPosting(ps.get(idx).accountId(),
                Money.of(ps.get(idx).amount().amountMinor(), "USD")));
        assertThatThrownBy(() -> build(ps)).isInstanceOf(InvalidEntryException.class);
    }
}
