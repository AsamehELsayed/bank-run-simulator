package com.bankrun.ledger;

/** A posting would take a non-negative account below zero. */
public class InsufficientFundsException extends LedgerException {

    private static final long serialVersionUID = 1L;

    private final long accountId;

    public InsufficientFundsException(long accountId) {
        super("Insufficient funds on account " + accountId);
        this.accountId = accountId;
    }

    public long accountId() {
        return accountId;
    }
}
