package com.bankrun.ledger;

/** The bank's withdrawal gate is closed. Transient: nothing is persisted, so the same key may be retried. */
public class WithdrawalGateClosedException extends LedgerException {

    private static final long serialVersionUID = 1L;

    private final long bankId;
    private final long accountId;

    public WithdrawalGateClosedException(long bankId, long accountId) {
        super("Withdrawals are suspended for bank " + bankId);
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
