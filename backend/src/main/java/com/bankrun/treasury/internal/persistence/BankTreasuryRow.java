package com.bankrun.treasury.internal.persistence;

import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.FailureReason;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** One {@code bank_treasury} row. {@code failureReason}, {@code failedAt}, {@code failedByKey} are null while OPERATING. */
public record BankTreasuryRow(
        long bankId,
        String currency,
        String idempotencyKey,
        String requestSha256,
        BankStatus status,
        FailureReason failureReason,
        Instant failedAt,
        String failedByKey,
        boolean cbFacilityEnabled,
        BigDecimal cbPenaltyRate,
        long depositInsuranceCapMinor,
        long initialEquityMinor,
        long cashAccountId,
        long equityAccountId,
        long hqlaL1AccountId,
        long hqlaL2aAccountId,
        long loansAccountId,
        long cbBorrowingAccountId,
        long fireSaleLossAccountId,
        long cbPenaltyAccountId,
        List<Long> seedDepositAccountIds,
        boolean withdrawalGateClosed) {

    /** A row as inserted: the withdrawal gate of a new bank is open. */
    public BankTreasuryRow(long bankId, String currency, String idempotencyKey, String requestSha256,
                           BankStatus status, FailureReason failureReason, Instant failedAt, String failedByKey,
                           boolean cbFacilityEnabled, BigDecimal cbPenaltyRate, long depositInsuranceCapMinor,
                           long initialEquityMinor, long cashAccountId, long equityAccountId, long hqlaL1AccountId,
                           long hqlaL2aAccountId, long loansAccountId, long cbBorrowingAccountId,
                           long fireSaleLossAccountId, long cbPenaltyAccountId, List<Long> seedDepositAccountIds) {
        this(bankId, currency, idempotencyKey, requestSha256, status, failureReason, failedAt, failedByKey,
                cbFacilityEnabled, cbPenaltyRate, depositInsuranceCapMinor, initialEquityMinor, cashAccountId,
                equityAccountId, hqlaL1AccountId, hqlaL2aAccountId, loansAccountId, cbBorrowingAccountId,
                fireSaleLossAccountId, cbPenaltyAccountId, seedDepositAccountIds, false);
    }
}
