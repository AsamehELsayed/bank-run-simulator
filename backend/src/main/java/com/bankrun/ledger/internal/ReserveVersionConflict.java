package com.bankrun.ledger.internal;

/** The optimistic fast path lost a race; the transaction rolls back and is retried. */
class ReserveVersionConflict extends RuntimeException {

    ReserveVersionConflict() {
        super("cash reserve changed concurrently", null, false, false);
    }
}
