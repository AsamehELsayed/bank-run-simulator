package com.bankrun.ledger;

/** A journal entry with this idempotency key already exists. */
public class DuplicateIdempotencyKeyException extends LedgerException {

    private static final long serialVersionUID = 1L;

    private final String idempotencyKey;

    public DuplicateIdempotencyKeyException(String idempotencyKey) {
        super("Duplicate idempotency key: " + idempotencyKey);
        this.idempotencyKey = idempotencyKey;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }
}
