package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Collection;
import java.util.Map;

/** Single writer of journal entries and customer balances. */
public interface LedgerService {

    /**
     * REQUIRED tx. Locks all posting accounts ORDER BY id FOR UPDATE, verifies they exist (404), currencies match
     * (CurrencyMismatchException), no non-negative account goes below 0 (InsufficientFundsException, defensive).
     * Inserts journal_entry + postings, updates account_balance by normal_sign*amount in SQL.
     * Duplicate journal idempotency key -> DuplicateIdempotencyKeyException.
     */
    PostedEntry post(NewEntry entry);

    /**
     * MANDATORY tx. SELECT ... FROM account_balance WHERE account_id IN (:ids) ORDER BY account_id FOR UPDATE.
     * Any missing id -> AccountNotFoundException.
     */
    Map<Long, AccountBalance> lockBalances(Collection<Long> accountIds);

    AccountBalance balanceOf(long accountId);

    ReconciliationReport reconcile(long bankId);

    /** readOnly; joins the caller's tx. SUM of natural balances per account type for the bank. */
    BalanceSheet balanceSheet(long bankId);

    /**
     * readOnly. Per CUSTOMER_DEPOSIT account: insured = LEAST(balance, cap), uninsured = GREATEST(balance - cap, 0).
     */
    DepositExposure depositExposure(long bankId, Money insuranceCap);

    /**
     * readOnly. {@link #balanceSheet} and {@link #depositExposure} in one pass over the bank's accounts, so the two
     * always agree and a large bank is scanned once.
     */
    BankPosition position(long bankId, Money insuranceCap);
}
