package com.bankrun.ledger;

/** Base type of ledger domain errors. */
public abstract class LedgerException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    protected LedgerException(String message) {
        super(message);
    }
}
