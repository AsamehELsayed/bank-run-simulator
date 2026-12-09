package com.bankrun.ledger;

/** A {@link NewEntry} violates a structural rule (balance, currency, key, ...). */
public class InvalidEntryException extends LedgerException {

    private static final long serialVersionUID = 1L;

    public InvalidEntryException(String message) {
        super(message);
    }
}
