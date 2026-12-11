package com.bankrun.ledger.internal;

import com.bankrun.common.CurrencyMismatchException;
import com.bankrun.common.Money;
import com.bankrun.ledger.AccountBalance;
import com.bankrun.ledger.AccountNotFoundException;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.BalanceSheet;
import com.bankrun.ledger.BankPosition;
import com.bankrun.ledger.DepositExposure;
import com.bankrun.ledger.DuplicateIdempotencyKeyException;
import com.bankrun.ledger.InsufficientFundsException;
import com.bankrun.ledger.InvalidEntryException;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.NewEntry;
import com.bankrun.ledger.NewPosting;
import com.bankrun.ledger.PostedEntry;
import com.bankrun.ledger.ReconciliationReport;
import com.bankrun.ledger.internal.persistence.AccountRepository;
import com.bankrun.ledger.internal.persistence.BalanceRepository;
import com.bankrun.ledger.internal.persistence.BalanceRow;
import com.bankrun.ledger.internal.persistence.BankRepository;
import com.bankrun.ledger.internal.persistence.JournalRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Currency;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * JdbcClient implementation of the ledger. Concurrency model: READ COMMITTED plus pessimistic row locks on
 * {@code account_balance}, always acquired by one {@code ORDER BY account_id FOR UPDATE} statement, so two
 * transactions touching overlapping accounts lock them in the same (ascending) order and cannot deadlock.
 */
@Service
class JdbcLedgerService implements LedgerService {

    private final BalanceRepository balances;
    private final AccountRepository accounts;
    private final JournalRepository journal;
    private final BankRepository banks;

    JdbcLedgerService(BalanceRepository balances, AccountRepository accounts, JournalRepository journal,
                      BankRepository banks) {
        this.banks = banks;
        this.balances = balances;
        this.accounts = accounts;
        this.journal = journal;
    }

    @Override
    @Transactional
    public PostedEntry post(NewEntry entry) {
        List<NewPosting> postings = entry.postings();

        // (1) lock in ascending id order. Calls the repository directly: a self-invocation of the
        // MANDATORY lockBalances() would bypass the Spring proxy, so the annotation would not apply.
        TreeSet<Long> sortedIds = new TreeSet<>();
        for (NewPosting p : postings) {
            sortedIds.add(p.accountId());
        }
        Map<Long, BalanceRow> locked = lockRows(sortedIds);

        List<Long> foreign = accounts.findIdsOutsideBank(sortedIds, entry.bankId());
        if (!foreign.isEmpty()) {
            throw new InvalidEntryException("account " + foreign.get(0) + " does not belong to bank " + entry.bankId());
        }

        // (2) + (3) currency and non-negative checks against the locked rows
        Map<Long, Long> deltas = new HashMap<>();
        Map<Long, Long> expectedAfter = new HashMap<>();
        for (NewPosting p : postings) {
            BalanceRow row = locked.get(p.accountId());
            Money amount = p.amount();
            if (!row.currency().equals(amount.currencyCode())) {
                throw new CurrencyMismatchException(Currency.getInstance(row.currency()), amount.currency());
            }
            long delta = Math.multiplyExact((long) row.normalSign(), amount.amountMinor());
            long newBalance = Math.addExact(row.balanceMinor(), delta);
            if (newBalance < 0 && !row.allowNegative()) {
                throw new InsufficientFundsException(row.accountId());
            }
            deltas.put(row.accountId(), delta);
            expectedAfter.put(row.accountId(), newBalance);
        }

        // (4) entry header; the DB assigns id and occurred_at
        JournalRepository.InsertedEntry inserted;
        try {
            inserted = journal.insertEntry(entry.bankId(), entry.kind(), entry.idempotencyKey(), entry.createdBy(),
                    entry.simRunId(), entry.simTime());
        } catch (DuplicateKeyException e) {
            throw new DuplicateIdempotencyKeyException(entry.idempotencyKey());
        }

        // (5) postings
        for (NewPosting p : postings) {
            journal.insertPosting(inserted.id(), p.accountId(), p.amount().amountMinor(), p.amount().currencyCode());
        }

        // (6) projections, in ascending id order, in the same transaction
        Map<Long, Money> balancesAfter = new LinkedHashMap<>();
        for (Long id : sortedIds) {
            long after = balances.applyDelta(id, deltas.get(id));
            if (after != expectedAfter.get(id)) {
                throw new IllegalStateException("balance of account " + id + " changed under lock: expected "
                        + expectedAfter.get(id) + " but was " + after);
            }
            balancesAfter.put(id, Money.of(after, locked.get(id).currency()));
        }

        // (7)
        return new PostedEntry(inserted.id(), entry.bankId(), entry.kind(), entry.idempotencyKey(),
                inserted.occurredAt(), postings, balancesAfter);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<Long, AccountBalance> lockBalances(Collection<Long> accountIds) {
        Map<Long, BalanceRow> locked = lockRows(new TreeSet<>(accountIds));
        Map<Long, AccountBalance> result = new LinkedHashMap<>();
        locked.forEach((id, row) -> result.put(id, toBalance(row)));
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public AccountBalance balanceOf(long accountId) {
        return balances.find(accountId).map(JdbcLedgerService::toBalance)
                .orElseThrow(() -> new AccountNotFoundException(accountId));
    }

    /**
     * Repeatable-read snapshot so the three queries see one consistent state even under concurrent posts.
     * D4: (a) per-entry sums, (b) trial balance, (c) projection drift. With no drift,
     * (sum of debit-normal natural balances) - (sum of credit-normal natural balances) = SUM(normal_sign * balance)
     * = SUM(all postings) = trial balance, so a clean report (b = 0, c empty) implies D4 (d)
     * (assets = liabilities + equity in natural signs); it needs no separate check.
     */
    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReconciliationReport reconcile(long bankId) {
        List<Long> unbalanced = journal.findUnbalancedEntryIds(bankId);
        long trial = journal.trialBalance(bankId);
        List<Long> drifted = journal.findDriftedAccountIds(bankId);
        return new ReconciliationReport(bankId, trial, unbalanced, drifted);
    }

    @Override
    @Transactional(readOnly = true)
    public BalanceSheet balanceSheet(long bankId) {
        Currency currency = currencyOf(bankId);
        Map<AccountType, Money> totals = new EnumMap<>(AccountType.class);
        balances.sumByType(bankId).forEach((type, sum) -> totals.put(type, new Money(sum, currency)));
        return new BalanceSheet(bankId, currency, totals);
    }

    @Override
    @Transactional(readOnly = true)
    public DepositExposure depositExposure(long bankId, Money insuranceCap) {
        Currency currency = currencyOf(bankId);
        if (insuranceCap == null || insuranceCap.isNegative() || !insuranceCap.currency().equals(currency)) {
            throw new InvalidEntryException("insurance cap must be non-negative and in " + currency);
        }
        BalanceRepository.DepositTotals t = balances.depositTotals(bankId, insuranceCap.amountMinor());
        return new DepositExposure(bankId, insuranceCap, new Money(t.total(), currency),
                new Money(t.insured(), currency), new Money(t.uninsured(), currency), t.accounts());
    }

    @Override
    @Transactional(readOnly = true)
    public BankPosition position(long bankId, Money insuranceCap) {
        Currency currency = currencyOf(bankId);
        if (insuranceCap == null || insuranceCap.isNegative() || !insuranceCap.currency().equals(currency)) {
            throw new InvalidEntryException("insurance cap must be non-negative and in " + currency);
        }
        Map<AccountType, BalanceRepository.DepositTotals> byType =
                balances.totalsByType(bankId, insuranceCap.amountMinor());
        Map<AccountType, Money> totals = new EnumMap<>(AccountType.class);
        byType.forEach((type, t) -> totals.put(type, new Money(t.total(), currency)));
        BalanceRepository.DepositTotals d = byType.getOrDefault(AccountType.CUSTOMER_DEPOSIT,
                new BalanceRepository.DepositTotals(0L, 0L, 0L, 0L));
        return new BankPosition(new BalanceSheet(bankId, currency, totals),
                new DepositExposure(bankId, insuranceCap, new Money(d.total(), currency),
                        new Money(d.insured(), currency), new Money(d.uninsured(), currency), d.accounts()));
    }

    private Currency currencyOf(long bankId) {
        return Currency.getInstance(banks.findCurrency(bankId)
                .orElseThrow(() -> new InvalidEntryException("bank not found: " + bankId)));
    }

    /** Ascending-id locked rows; every requested id must exist. */
    private Map<Long, BalanceRow> lockRows(TreeSet<Long> sortedIds) {
        List<BalanceRow> rows = balances.lockForUpdate(new ArrayList<>(sortedIds));
        Map<Long, BalanceRow> byId = new LinkedHashMap<>();
        for (BalanceRow row : rows) {
            byId.put(row.accountId(), row);
        }
        for (Long id : sortedIds) {
            if (!byId.containsKey(id)) {
                throw new AccountNotFoundException(id);
            }
        }
        return byId;
    }

    private static AccountBalance toBalance(BalanceRow row) {
        return new AccountBalance(row.accountId(), Money.of(row.balanceMinor(), row.currency()), row.allowNegative());
    }
}
