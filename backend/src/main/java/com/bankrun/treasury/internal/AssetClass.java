package com.bankrun.treasury.internal;

import com.bankrun.ledger.AccountType;
import java.math.BigDecimal;

/**
 * Treasury reference data for one asset class (read-only, seeded by V7).
 *
 * @param haircut          Basel LCR haircut
 * @param fireSaleDiscount price discount when sold immediately: proceeds = book x (1 - discount)
 * @param cbHaircut        central-bank collateral haircut; null when not eligible collateral
 */
public record AssetClass(
        String code,
        AccountType accountType,
        BigDecimal haircut,
        BigDecimal fireSaleDiscount,
        BigDecimal cbHaircut,
        int liquidationHours,
        int waterfallRank) {}
