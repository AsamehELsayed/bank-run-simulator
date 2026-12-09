package com.bankrun.ledger;

/** Lifecycle of a withdrawal request. M1 writes only SETTLED and REJECTED. */
public enum WithdrawalStatus { PENDING, SETTLED, REJECTED, QUEUED }
