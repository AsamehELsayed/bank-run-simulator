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

    Optional<AccountView> findAccount(long accountId);

    long cashReserveOf(long bankId);
}
