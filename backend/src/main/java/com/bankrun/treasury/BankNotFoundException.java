package com.bankrun.treasury;

/** No treasury-managed bank with this id. */
public class BankNotFoundException extends TreasuryException {

    private static final long serialVersionUID = 1L;

    private final long bankId;

    public BankNotFoundException(long bankId) {
        super("Bank not found or not managed by treasury: " + bankId);
        this.bankId = bankId;
    }

    public long bankId() {
        return bankId;
    }
}
