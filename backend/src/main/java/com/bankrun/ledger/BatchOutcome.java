package com.bankrun.ledger;

/** Per-request result of {@link BatchLedgerService#settleWithdrawals}. */
public enum BatchOutcome { SETTLED, REJECTED_INSUFFICIENT_FUNDS, REJECTED_BANK_FAILED, REJECTED_GATE_CLOSED }
