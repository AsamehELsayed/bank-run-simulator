package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.UUID;

/**
 * Test helper for the ledger tests (also used by the later withdrawal tests). Every call creates fresh data
 * with unique keys: the ledger is append-only, so tests isolate themselves by using a new bank each time
 * instead of cleaning up. Not a Spring bean; construct with {@code new LedgerFixtures(accountService)}.
 */
public final class LedgerFixtures {

    private final AccountService accounts;

    public LedgerFixtures(AccountService accounts) {
        this.accounts = accounts;
    }

    /** A fresh bank whose cash reserve holds {@code capitalMinor} and whose equity is {@code capitalMinor}. */
    public BankAccounts newBank(long capitalMinor, String currency) {
        return accounts.openBank("test-bank-" + uniqueKey(), Money.of(capitalMinor, currency), uniqueKey());
    }

    /** A fresh customer deposit account at the bank, funded with {@code amountMinor} through a DEPOSIT entry. */
    public long newFundedCustomer(BankAccounts bank, long amountMinor) {
        long account = accounts.openCustomerDepositAccount(bank.bankId(), null);
        if (amountMinor > 0) {
            accounts.deposit(account, new Money(amountMinor, bank.currency()), uniqueKey());
        }
        return account;
    }

    public static String uniqueKey() {
        return UUID.randomUUID().toString();
    }
}
