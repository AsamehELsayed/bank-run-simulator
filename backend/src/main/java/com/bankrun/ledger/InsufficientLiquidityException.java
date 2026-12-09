package com.bankrun.ledger;

/** The bank's cash reserve cannot cover an otherwise valid withdrawal. Nothing is persisted. */
public class InsufficientLiquidityException extends LedgerException {

    private static final long serialVersionUID = 1L;

    private final long bankId;
    private final long accountId;

    public InsufficientLiquidityException(long bankId, long accountId) {
        super("Bank " + bankId + " cash reserve cannot cover withdrawal from account " + accountId);
        this.bankId = bankId;
        this.accountId = accountId;
    }

    public long bankId() {
        return bankId;
    }

    public long accountId() {
        return accountId;
    }
}
