package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.time.Instant;

/**
 * Outcome of a withdrawal, always built from the persisted {@code withdrawal_request} row so an original result
 * and a replay are identical in every field except {@code replayed}. For REJECTED, {@code journalEntryId},
 * {@code balanceAfter} and {@code settledAt} are null.
 */
public record WithdrawalResult(long withdrawalId, long accountId, Money amount, WithdrawalStatus status,
                               RejectReason rejectReason, Long journalEntryId, Money balanceAfter,
                               Instant requestedAt, Instant settledAt, boolean replayed) {

    public WithdrawalResult withReplayed(boolean value) {
        return new WithdrawalResult(withdrawalId, accountId, amount, status, rejectReason, journalEntryId,
                balanceAfter, requestedAt, settledAt, value);
    }
}
