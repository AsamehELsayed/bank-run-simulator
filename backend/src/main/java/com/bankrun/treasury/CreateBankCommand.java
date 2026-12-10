package com.bankrun.treasury;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.List;

/**
 * Request to create a bank with an initial balance sheet. Equity is derived:
 * {@code cash + L1 + L2A + loans - sum(deposits)} and must be positive. {@code cbPenaltyRate} null means the default.
 */
public record CreateBankCommand(String name, Currency currency, long cashMinor, long hqlaL1Minor, long hqlaL2aMinor,
                                long loansMinor, List<Long> depositsMinor, long depositInsuranceCapMinor,
                                boolean centralBankFacilityEnabled, BigDecimal cbPenaltyRate,
                                String idempotencyKey) {}
