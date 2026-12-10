package com.bankrun.treasury.web;

import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.FailureReason;
import com.bankrun.treasury.LiquidityReport;
import java.time.Instant;

/**
 * Body of {@code GET /api/banks/{id}/liquidity}. Money fields are {@code long} minor units. {@code lcr} and
 * {@code cbPenaltyRate} are rendered as plain Strings (never JSON floats) or null.
 */
public record LiquidityResponseBody(
        long bankId,
        String currency,
        BankStatus status,
        FailureReason failureReason,
        Instant failedAt,
        long cashMinor,
        long hqlaL1Minor,
        long hqlaL2aMinor,
        long loansMinor,
        long totalAssetsMinor,
        long customerDepositsMinor,
        long insuredDepositsMinor,
        long uninsuredDepositsMinor,
        long cbBorrowingMinor,
        long realizedLossesMinor,
        long equityMinor,
        long hqlaAfterHaircutMinor,
        long netOutflows30dMinor,
        String lcr,
        boolean lcrCompliant,
        int survivalHorizonHours,
        boolean survivalHorizonCapped,
        boolean centralBankFacilityEnabled,
        String cbPenaltyRate,
        long depositInsuranceCapMinor,
        boolean balanceSheetBalanced) {

    public static LiquidityResponseBody from(LiquidityReport r) {
        return new LiquidityResponseBody(
                r.bankId(),
                r.currency(),
                r.status(),
                r.failureReason(),
                r.failedAt(),
                r.cashMinor(),
                r.hqlaL1Minor(),
                r.hqlaL2aMinor(),
                r.loansMinor(),
                r.totalAssetsMinor(),
                r.customerDepositsMinor(),
                r.insuredDepositsMinor(),
                r.uninsuredDepositsMinor(),
                r.cbBorrowingMinor(),
                r.realizedLossesMinor(),
                r.equityMinor(),
                r.hqlaAfterHaircutMinor(),
                r.netOutflows30dMinor(),
                r.lcr() == null ? null : r.lcr().toPlainString(),
                r.lcrCompliant(),
                r.survivalHorizonHours(),
                r.survivalHorizonCapped(),
                r.centralBankFacilityEnabled(),
                r.cbPenaltyRate() == null ? null : r.cbPenaltyRate().toPlainString(),
                r.depositInsuranceCapMinor(),
                r.balanceSheetBalanced());
    }
}
