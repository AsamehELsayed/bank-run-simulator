package com.bankrun.ledger.internal;

import com.bankrun.common.CurrencyMismatchException;
import com.bankrun.common.Money;
import com.bankrun.ledger.AccountNotFoundException;
import com.bankrun.ledger.AccountService;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.AccountView;
import com.bankrun.ledger.BankAccounts;
import com.bankrun.ledger.EntryKind;
import com.bankrun.ledger.InvalidEntryException;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.NewEntry;
import com.bankrun.ledger.NewPosting;
import com.bankrun.ledger.PostedEntry;
import com.bankrun.ledger.internal.persistence.AccountRepository;
import com.bankrun.ledger.internal.persistence.AccountRow;
import com.bankrun.ledger.internal.persistence.BalanceRepository;
import com.bankrun.ledger.internal.persistence.BankRepository;
import java.util.Currency;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Bank and account lifecycle on top of {@link LedgerService}. */
@Service
class JdbcAccountService implements AccountService {

    private static final String SYSTEM = "system";

    private final BankRepository banks;
    private final AccountRepository accounts;
    private final BalanceRepository balances;
    private final LedgerService ledger;

    JdbcAccountService(BankRepository banks, AccountRepository accounts, BalanceRepository balances,
                       LedgerService ledger) {
        this.banks = banks;
        this.accounts = accounts;
        this.balances = balances;
        this.ledger = ledger;
    }

    @Override
    @Transactional
    public BankAccounts openBank(String name, Money openingCapital, String idempotencyKey) {
        if (openingCapital == null || !openingCapital.isPositive()) {
            throw new InvalidEntryException("opening capital must be positive");
        }
        IdempotencyKeys.validate(idempotencyKey);
        String currency = openingCapital.currencyCode();
        long bankId = banks.insert(name, currency);
        long cash = createAccount(bankId, AccountType.CASH_RESERVE, null, currency);
        long equity = createAccount(bankId, AccountType.EQUITY, null, currency);
        ledger.post(NewEntry.of(bankId, EntryKind.CAPITAL, "capital:" + idempotencyKey, SYSTEM,
                new NewPosting(cash, openingCapital),
                new NewPosting(equity, openingCapital.negate())));
        return new BankAccounts(bankId, openingCapital.currency(), cash, equity);
    }

    @Override
    @Transactional
    public long openCustomerDepositAccount(long bankId, Long customerId) {
        String currency = banks.findCurrency(bankId)
                .orElseThrow(() -> new InvalidEntryException("bank not found: " + bankId));
        return createAccount(bankId, AccountType.CUSTOMER_DEPOSIT, customerId, currency);
    }

    @Override
    @Transactional
    public long openBankAccount(long bankId, AccountType type) {
        if (type == AccountType.CUSTOMER_DEPOSIT || type == AccountType.CASH_RESERVE || type == AccountType.EQUITY) {
            throw new InvalidEntryException("not a treasury bank-level account type: " + type);
        }
        String currency = banks.findCurrency(bankId)
                .orElseThrow(() -> new InvalidEntryException("bank not found: " + bankId));
        return createAccount(bankId, type, null, currency);
    }

    @Override
    @Transactional
    public PostedEntry deposit(long customerAccountId, Money amount, String idempotencyKey) {
        if (amount == null || !amount.isPositive()) {
            throw new InvalidEntryException("deposit amount must be positive");
        }
        IdempotencyKeys.validate(idempotencyKey);
        AccountRow account = accounts.find(customerAccountId)
                .orElseThrow(() -> new AccountNotFoundException(customerAccountId));
        if (account.type() != AccountType.CUSTOMER_DEPOSIT) {
            throw new InvalidEntryException("account " + customerAccountId + " is not a customer deposit account");
        }
        if (!account.currency().equals(amount.currencyCode())) {
            throw new CurrencyMismatchException(Currency.getInstance(account.currency()), amount.currency());
        }
        long cash = cashReserveOf(account.bankId());
        return ledger.post(NewEntry.of(account.bankId(), EntryKind.DEPOSIT, "deposit:" + idempotencyKey, SYSTEM,
                new NewPosting(cash, amount),
                new NewPosting(customerAccountId, amount.negate())));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<AccountView> findAccount(long accountId) {
        return accounts.find(accountId).map(r -> new AccountView(r.id(), r.bankId(), r.type(),
                Currency.getInstance(r.currency()), r.customerId()));
    }

    /** @return the id of the bank's CASH_RESERVE account */
    @Override
    @Transactional(readOnly = true)
    public long cashReserveOf(long bankId) {
        return accounts.findIdByBankAndType(bankId, AccountType.CASH_RESERVE)
                .orElseThrow(() -> new InvalidEntryException("bank has no cash reserve account: " + bankId));
    }

    private long createAccount(long bankId, AccountType type, Long customerId, String currency) {
        long id = accounts.insert(bankId, type, customerId, currency);
        balances.insert(id, currency, type.normalSign(), type.allowNegative());
        return id;
    }
}
