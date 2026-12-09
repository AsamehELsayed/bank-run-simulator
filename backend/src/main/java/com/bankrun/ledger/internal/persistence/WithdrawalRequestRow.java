package com.bankrun.ledger.internal.persistence;

import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalStatus;
import java.time.Instant;

/** A row of {@code withdrawal_request}. Nullable: rejectReason, journalEntryId, balanceAfterMinor, settledAt. */
public record WithdrawalRequestRow(long id, long accountId, long amountMinor, String currency,
                                   WithdrawalStatus status, RejectReason rejectReason, String idempotencyKey,
                                   Long journalEntryId, Long balanceAfterMinor, Instant requestedAt,
                                   Instant settledAt) {}
