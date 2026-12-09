package com.bankrun.ledger;

/** The idempotency key is blank, longer than 255 characters or not printable ASCII (0x21-0x7E). */
public class InvalidIdempotencyKeyException extends LedgerException {

    private static final long serialVersionUID = 1L;

    public InvalidIdempotencyKeyException(String reason) {
        super("Invalid idempotency key: " + reason);
    }
}
