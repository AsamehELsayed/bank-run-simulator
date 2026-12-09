package com.bankrun.ledger;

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
}
