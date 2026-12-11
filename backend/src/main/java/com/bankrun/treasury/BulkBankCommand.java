package com.bankrun.treasury;

import java.math.BigDecimal;
import java.util.Currency;

/**
 * Request of {@link TreasuryService#createBulkBank}: the same balance sheet as {@link CreateBankCommand}, with the
 * deposits as an array (1..1_000_000). {@code idempotencyKey} and {@code depositKeyPrefix} must start with
 * {@code sim:}, a namespace no client key can reach. {@code simRunId} (nullable) is stamped on the deposit and
 * asset-purchase entries together with sim time 0. {@code cbPenaltyRate} null means the default. The array is copied.
 */
public record BulkBankCommand(String name, Currency currency, long cashMinor, long hqlaL1Minor, long hqlaL2aMinor,
                              long loansMinor, long[] depositsMinor, long depositInsuranceCapMinor,
                              boolean centralBankFacilityEnabled, BigDecimal cbPenaltyRate,
                              String idempotencyKey, String depositKeyPrefix, Long simRunId) {

    public BulkBankCommand {
        depositsMinor = depositsMinor == null ? null : depositsMinor.clone();
    }
}
