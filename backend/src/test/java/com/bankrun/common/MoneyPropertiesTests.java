package com.bankrun.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Currency;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class MoneyPropertiesTests {

    private static final Currency EGP = Currency.getInstance("EGP");
    private static final long BOUND = 1_000_000_000_000_000L; // 10^15

    @Provide
    Arbitrary<Money> money() {
        return Arbitraries.longs().between(-BOUND, BOUND).map(v -> new Money(v, EGP));
    }

    @Property
    void plusIsCommutative(@ForAll("money") Money a, @ForAll("money") Money b) {
        assertThat(a.plus(b)).isEqualTo(b.plus(a));
    }

    @Property
    void plusIsAssociative(@ForAll("money") Money a, @ForAll("money") Money b, @ForAll("money") Money c) {
        assertThat(a.plus(b).plus(c)).isEqualTo(a.plus(b.plus(c)));
    }

    @Property
    void plusThenMinusRestores(@ForAll("money") Money a, @ForAll("money") Money b) {
        assertThat(a.plus(b).minus(b)).isEqualTo(a);
    }

    @Property
    void plusNegateIsZero(@ForAll("money") Money a) {
        assertThat(a.plus(a.negate()).isZero()).isTrue();
    }

    @Property
    void sumEqualsFoldOfPlus(@ForAll("moneyList") List<Money> items) {
        Money folded = Money.zero(EGP);
        for (Money m : items) {
            folded = folded.plus(m);
        }
        assertThat(Money.sum(EGP, items)).isEqualTo(folded);
    }

    @Provide
    Arbitrary<List<Money>> moneyList() {
        return money().list().ofMaxSize(50);
    }
}
