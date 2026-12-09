package com.bankrun.ledger;

/** An idempotency key was already used for a different account, amount or currency. */
public class IdempotencyKeyReusedException extends LedgerException {

    private static final long serialVersionUID = 1L;

    private final String idempotencyKey;

    public IdempotencyKeyReusedException(String idempotencyKey) {
        super("Idempotency key already used with a different request: " + idempotencyKey);
        this.idempotencyKey = idempotencyKey;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }
}
