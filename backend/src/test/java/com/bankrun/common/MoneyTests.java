package com.bankrun.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import java.util.List;
import org.junit.jupiter.api.Test;

class MoneyTests {

    private static final Currency EGP = Currency.getInstance("EGP");

    @Test
    void invalidCurrencyCodeIsRejected() {
        assertThatThrownBy(() -> Money.of(1, "XYZ1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of(1, "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of(1, "ZZZ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void mismatchedCurrenciesAreRejected() {
        Money egp = Money.of(100, "EGP");
        Money usd = Money.of(100, "USD");
        assertThatThrownBy(() -> egp.plus(usd)).isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> egp.minus(usd)).isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> egp.compareAmount(usd)).isInstanceOf(CurrencyMismatchException.class);
        assertThatThrownBy(() -> egp.isGreaterThanOrEqualTo(usd)).isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void overflowThrows() {
        Money max = Money.of(Long.MAX_VALUE, "EGP");
        assertThatThrownBy(() -> max.plus(Money.of(1, "EGP"))).isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.of(Long.MIN_VALUE, "EGP").minus(Money.of(1, "EGP")))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void negateOfMinValueThrows() {
        assertThatThrownBy(() -> Money.of(Long.MIN_VALUE, "EGP").negate()).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void toStringHasNoDecimalPoint() {
        String s = Money.of(12345, "EGP").toString();
        assertThat(s).isEqualTo("EGP 12345 minor");
        assertThat(s).doesNotContain(".");
    }

    @Test
    void recordEquality() {
        assertThat(Money.of(5, "EGP")).isEqualTo(Money.of(5, "EGP")).hasSameHashCodeAs(Money.of(5, "EGP"));
        assertThat(Money.of(5, "EGP")).isNotEqualTo(Money.of(6, "EGP"));
        assertThat(Money.of(5, "EGP")).isNotEqualTo(Money.of(5, "USD"));
    }

    @Test
    void sumOfEmptyIsZero() {
        assertThat(Money.sum(EGP, List.of())).isEqualTo(Money.zero(EGP));
        assertThat(Money.sum(EGP, List.of()).isZero()).isTrue();
    }

    @Test
    void sumWithMixedCurrencyThrows() {
        List<Money> items = List.of(Money.of(1, "EGP"), Money.of(1, "USD"));
        assertThatThrownBy(() -> Money.sum(EGP, items)).isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void signAndComparison() {
        assertThat(Money.of(1, "EGP").isPositive()).isTrue();
        assertThat(Money.of(-1, "EGP").isNegative()).isTrue();
        assertThat(Money.of(0, "EGP").isZero()).isTrue();
        assertThat(Money.of(5, "EGP").isGreaterThanOrEqualTo(Money.of(5, "EGP"))).isTrue();
        assertThat(Money.of(4, "EGP").compareAmount(Money.of(5, "EGP"))).isNegative();
        assertThat(Money.of(5, "EGP").currencyCode()).isEqualTo("EGP");
    }
}
