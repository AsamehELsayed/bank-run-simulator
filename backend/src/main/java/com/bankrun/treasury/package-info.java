/**
 * Treasury module: owns the bank's assets (cash, bonds, loans) and their sale
 * (liquidity waterfall); every movement is recorded through ledger entries.
 *
 * <p>Intended dependency direction: treasury depends on ledger (treasury to ledger).
 */
@ApplicationModule(displayName = "Treasury")
package com.bankrun.treasury;

import org.springframework.modulith.ApplicationModule;
