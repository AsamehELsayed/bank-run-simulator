package com.bankrun.ledger.web;

import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalStatus;
import java.time.Instant;

/**
 * Success body of a withdrawal. Built only from the persisted result, so the original 201 and a 200 replay
 * serialize to identical bytes. Amounts are {@code long} minor units; no floating point anywhere.
 */
public record WithdrawalResponseBody(
        long withdrawalId,
        long accountId,
        long amountMinor,
        String currency,
        WithdrawalStatus status,
        Long journalEntryId,
        Long balanceAfterMinor,
        Instant requestedAt,
        Instant settledAt) {

    public static WithdrawalResponseBody from(WithdrawalResult result) {
        return new WithdrawalResponseBody(
                result.withdrawalId(),
                result.accountId(),
                result.amount().amountMinor(),
                result.amount().currencyCode(),
                result.status(),
                result.journalEntryId(),
                result.balanceAfter() == null ? null : result.balanceAfter().amountMinor(),
                result.requestedAt(),
                result.settledAt());
    }
}
