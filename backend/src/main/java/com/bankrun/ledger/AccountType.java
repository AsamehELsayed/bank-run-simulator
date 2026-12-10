package com.bankrun.ledger;

/**
 * Ledger account types. Sign convention: postings are signed (debit positive, credit negative);
 * {@code balance = normalSign * SUM(postings)}, so balances are always shown in their natural sign.
 */
public enum AccountType {
    CUSTOMER_DEPOSIT(-1, false),
    CASH_RESERVE(1, false),
    HQLA_L1(1, false),
    HQLA_L2A(1, false),
    LOANS(1, false),
    CB_BORROWING(-1, false),
    EQUITY(-1, true),
    FIRE_SALE_LOSS(1, false),
    CB_PENALTY_EXPENSE(1, false);

    private final int normalSign;
    private final boolean allowNegative;

    AccountType(int normalSign, boolean allowNegative) {
        this.normalSign = normalSign;
        this.allowNegative = allowNegative;
    }

    /** +1 for debit-normal (asset) accounts, -1 for credit-normal (liability/equity) accounts. */
    public int normalSign() {
        return normalSign;
    }

    /** Whether the natural-sign balance may go below zero. */
    public boolean allowNegative() {
        return allowNegative;
    }
}
