package com.bankrun.treasury;

import java.math.BigDecimal;
import java.time.Instant;

/** Liquidity snapshot of one bank (consistent REPEATABLE_READ view). Money in minor units; {@code lcr} at scale 6 or null. */
public record LiquidityReport(long bankId, String currency, BankStatus status, FailureReason failureReason,
                              Instant failedAt, long cashMinor, long hqlaL1Minor, long hqlaL2aMinor, long loansMinor,
                              long totalAssetsMinor, long customerDepositsMinor, long insuredDepositsMinor,
                              long uninsuredDepositsMinor, long cbBorrowingMinor, long realizedLossesMinor,
                              long equityMinor, long hqlaAfterHaircutMinor, long netOutflows30dMinor,
                              BigDecimal lcr, boolean lcrCompliant, int survivalHorizonHours,
                              boolean survivalHorizonCapped, boolean centralBankFacilityEnabled,
                              BigDecimal cbPenaltyRate, long depositInsuranceCapMinor,
                              boolean balanceSheetBalanced) {}
