package com.bankrun.ledger;

/**
 * Set-based ledger writes for the economic run (M3 plan D2). Same guarantees as {@link LedgerService#post}: 2-leg
 * entries that sum to 0, projection updated in the same transaction, unique journal keys, ascending lock order.
 */
public interface BatchLedgerService {

    /**
     * MANDATORY tx. Opens n CUSTOMER_DEPOSIT accounts (customer_id NULL) in the bank's currency and posts one DEPOSIT
     * entry per account (Dr CASH_RESERVE +b_i, Cr customer -b_i), key = journalKeyPrefix + i (i = 0..n-1).
     * Account ids ascend with i. Unknown bank -> InvalidEntryException; duplicate key ->
     * DuplicateIdempotencyKeyException (tx aborted).
     */
    OpenedDepositAccounts openFundedDepositAccounts(OpenDepositAccountsCommand cmd);

    /** MANDATORY tx. Settles withdrawals in array order (= priority if liquidity runs out). Algorithm: M3 plan D3. */
    BatchWithdrawalResult settleWithdrawals(WithdrawalBatch batch);

    /** readOnly. Natural balances in input order; any missing id -> AccountNotFoundException. */
    long[] balancesOf(long[] accountIds);
}
