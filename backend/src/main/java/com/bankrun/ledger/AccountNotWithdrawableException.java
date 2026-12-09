package com.bankrun.ledger;

/** The account is not a customer deposit account. */
public class AccountNotWithdrawableException extends LedgerException {

    private static final long serialVersionUID = 1L;

    private final long accountId;
    private final AccountType type;

    public AccountNotWithdrawableException(long accountId, AccountType type) {
        super("Account " + accountId + " of type " + type + " is not withdrawable");
        this.accountId = accountId;
        this.type = type;
    }

    public long accountId() {
        return accountId;
    }

    public AccountType type() {
        return type;
    }
}
