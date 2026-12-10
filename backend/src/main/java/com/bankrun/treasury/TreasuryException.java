package com.bankrun.treasury;

/** Base type of treasury domain errors. */
public abstract class TreasuryException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    protected TreasuryException(String message) {
        super(message);
    }
}
