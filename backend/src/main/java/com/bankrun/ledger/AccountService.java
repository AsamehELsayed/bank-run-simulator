package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Optional;

/** Account and bank lifecycle operations, implemented on top of the ledger. */
public interface AccountService {

    /** Creates bank + CASH_RESERVE + EQUITY accounts and posts the CAPITAL entry. */
    BankAccounts openBank(String name, Money openingCapital, String idempotencyKey);

    /** Creates a customer deposit account with a zero balance row. */
    long openCustomerDepositAccount(long bankId, Long customerId);

    /** Journal idempotency key is {@code "deposit:" + idempotencyKey}. */
    PostedEntry deposit(long customerAccountId, Money amount, String idempotencyKey);

    /**
     * REQUIRED tx. Bank-level account (HQLA_L1, HQLA_L2A, LOANS, CB_BORROWING, FIRE_SALE_LOSS, CB_PENALTY_EXPENSE)
     * with a zero balance row; other types -> InvalidEntryException; duplicate -> DB singleton index.
     */
    long openBankAccount(long bankId, AccountType type);

    Optional<AccountView> findAccount(long accountId);

    long cashReserveOf(long bankId);
}
