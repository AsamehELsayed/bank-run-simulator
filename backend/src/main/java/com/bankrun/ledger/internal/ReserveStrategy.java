package com.bankrun.ledger.internal;

/** How a plain approved withdrawal updates the cash reserve (M5). */
enum ReserveStrategy {
    /** One reserve row, locked with the whole lock set before any decision. */
    PESSIMISTIC,
    /** One reserve row, never locked by a read; a versioned UPDATE at the end, retried on conflict. */
    OPTIMISTIC,
    /** The reserve is split over several rows; a withdrawal locks only its customer and one shard. */
    SHARDED
}
