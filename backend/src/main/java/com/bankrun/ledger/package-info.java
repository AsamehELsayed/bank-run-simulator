/**
 * Ledger module: the double-entry core and the single writer of customer balances,
 * journal entries and postings (append-only; each entry sums to zero).
 *
 * <p>Intended dependency direction: treasury and simulation depend on ledger;
 * ledger depends on no other business module and communicates outward via events.
 */
@ApplicationModule(displayName = "Ledger")
package com.bankrun.ledger;

import org.springframework.modulith.ApplicationModule;
