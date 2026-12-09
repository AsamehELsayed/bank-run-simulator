package com.bankrun.ledger;

/** An account id does not exist. */
public class AccountNotFoundException extends LedgerException {

    private static final long serialVersionUID = 1L;

    private final long accountId;

    public AccountNotFoundException(long accountId) {
        super("Account not found: " + accountId);
        this.accountId = accountId;
    }

    public long accountId() {
        return accountId;
    }
}
