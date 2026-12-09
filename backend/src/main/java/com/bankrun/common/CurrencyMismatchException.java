package com.bankrun.common;

import java.util.Currency;

/** Thrown when an operation would mix two different currencies. */
public class CurrencyMismatchException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String expected;
    private final String actual;

    public CurrencyMismatchException(Currency expected, Currency actual) {
        super("Currency mismatch: expected " + expected.getCurrencyCode() + " but was " + actual.getCurrencyCode());
        this.expected = expected.getCurrencyCode();
        this.actual = actual.getCurrencyCode();
    }

    public String expectedCode() {
        return expected;
    }

    public String actualCode() {
        return actual;
    }
}
