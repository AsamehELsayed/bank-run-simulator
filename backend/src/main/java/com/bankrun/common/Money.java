package com.bankrun.common;

import java.util.Currency;
import java.util.Objects;

/**
 * An amount of money in minor units (cents, piastres) of one ISO-4217 currency.
 *
 * <p>Minor units are the smallest indivisible unit of the currency, so 12345 minor EGP is 123.45 EGP.
 * Amounts are exact {@code long} integers: no floating point, no rounding. Arithmetic is overflow-safe
 * and throws {@link ArithmeticException} instead of wrapping. Mixing currencies throws
 * {@link CurrencyMismatchException}. Amounts may be negative (signed postings, balances).
 */
public record Money(long amountMinor, Currency currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
    }

    /** @throws IllegalArgumentException if the code is not a valid ISO-4217 code */
    public static Money of(long amountMinor, String currencyCode) {
        Objects.requireNonNull(currencyCode, "currencyCode");
        return new Money(amountMinor, Currency.getInstance(currencyCode));
    }

    public static Money zero(Currency currency) {
        return new Money(0L, currency);
    }

    /** Sums items of the given currency; empty input yields zero. */
    public static Money sum(Currency currency, Iterable<Money> items) {
        Money total = zero(currency);
        for (Money item : items) {
            total = total.plus(item);
        }
        return total;
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(amountMinor, other.amountMinor), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(amountMinor, other.amountMinor), currency);
    }

    public Money negate() {
        return new Money(Math.negateExact(amountMinor), currency);
    }

    public boolean isZero() {
        return amountMinor == 0L;
    }

    public boolean isPositive() {
        return amountMinor > 0L;
    }

    public boolean isNegative() {
        return amountMinor < 0L;
    }

    public int compareAmount(Money other) {
        requireSameCurrency(other);
        return Long.compare(amountMinor, other.amountMinor);
    }

    public boolean isGreaterThanOrEqualTo(Money other) {
        return compareAmount(other) >= 0;
    }

    public String currencyCode() {
        return currency.getCurrencyCode();
    }

    @Override
    public String toString() {
        return currency.getCurrencyCode() + " " + amountMinor + " minor";
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other");
        if (!currency.equals(other.currency)) {
            throw new CurrencyMismatchException(currency, other.currency);
        }
    }
}
