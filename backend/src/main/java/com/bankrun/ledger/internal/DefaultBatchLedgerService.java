package com.bankrun.ledger.internal;

import com.bankrun.common.Money;
import com.bankrun.ledger.AccountBalance;
import com.bankrun.ledger.AccountNotFoundException;
import com.bankrun.ledger.AccountService;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.ledger.BatchOutcome;
import com.bankrun.ledger.BatchWithdrawalResult;
import com.bankrun.ledger.DuplicateIdempotencyKeyException;
import com.bankrun.ledger.EntryKind;
import com.bankrun.ledger.InsufficientLiquidityException;
import com.bankrun.ledger.InvalidEntryException;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.LiquidityPort;
import com.bankrun.ledger.LiquidityResult;
import com.bankrun.ledger.OpenDepositAccountsCommand;
import com.bankrun.ledger.OpenedDepositAccounts;
import com.bankrun.ledger.WithdrawalBatch;
import com.bankrun.ledger.internal.persistence.AccountRepository;
import com.bankrun.ledger.internal.persistence.BalanceRepository;
import com.bankrun.ledger.internal.persistence.BalanceRow;
import com.bankrun.ledger.internal.persistence.BankRepository;
import com.bankrun.ledger.internal.persistence.JournalRepository;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Set-based batch posting (M3 plan D2/D3). Every flush is 4 round-trips whatever its size: pre-allocate entry ids,
 * insert entries, insert postings, update balances. Each deposit and withdrawal is its own 2-leg entry.
 */
@Service
class DefaultBatchLedgerService implements BatchLedgerService {

    private final LedgerService ledger;
    private final AccountService accountService;
    private final AccountRepository accounts;
    private final BalanceRepository balances;
    private final JournalRepository journal;
    private final BankRepository banks;
    private final ObjectProvider<LiquidityPort> liquidityPort;
    private final ReserveShards shards;

    DefaultBatchLedgerService(LedgerService ledger, AccountService accountService, AccountRepository accounts,
                              BalanceRepository balances, JournalRepository journal, BankRepository banks,
                              ObjectProvider<LiquidityPort> liquidityPort, ReserveShards shards) {
        this.shards = shards;
        this.ledger = ledger;
        this.accountService = accountService;
        this.accounts = accounts;
        this.balances = balances;
        this.journal = journal;
        this.banks = banks;
        this.liquidityPort = liquidityPort;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public OpenedDepositAccounts openFundedDepositAccounts(OpenDepositAccountsCommand cmd) {
        long bankId = cmd.bankId();
        String currency = banks.findCurrency(bankId)
                .orElseThrow(() -> new InvalidEntryException("bank not found: " + bankId));
        long reserveId = accountService.cashReserveOf(bankId);
        long reserveBefore = lockRows(new long[] {reserveId}).get(0).balanceMinor();

        long[] opening = cmd.openingMinor();
        int n = opening.length;
        long[] accountIds = accounts.nextAccountIds(n);
        accounts.insertDepositAccounts(accountIds, bankId, currency);
        AccountType type = AccountType.CUSTOMER_DEPOSIT;
        balances.insertBalances(accountIds, currency, type.normalSign(), type.allowNegative(), opening);

        long[] entryIds = journal.nextEntryIds(n);
        String[] keys = new String[n];
        long[] postingEntries = new long[2 * n];
        long[] postingAccounts = new long[2 * n];
        long[] postingAmounts = new long[2 * n];
        long total = 0L;
        for (int i = 0; i < n; i++) {
            keys[i] = cmd.journalKeyPrefix() + i;
            postingEntries[2 * i] = entryIds[i];
            postingAccounts[2 * i] = reserveId;
            postingAmounts[2 * i] = opening[i];
            postingEntries[2 * i + 1] = entryIds[i];
            postingAccounts[2 * i + 1] = accountIds[i];
            postingAmounts[2 * i + 1] = -opening[i];
            total = Math.addExact(total, opening[i]);
        }
        insertEntries(entryIds, bankId, cmd.simRunId(), EntryKind.DEPOSIT, keys, cmd.simTime(), cmd.createdBy(),
                cmd.journalKeyPrefix());
        journal.insertPostings(postingEntries, postingAccounts, postingAmounts, currency);
        applyChecked(new long[] {reserveId}, new long[] {total}, new long[] {Math.addExact(reserveBefore, total)});

        return new OpenedDepositAccounts(bankId, Currency.getInstance(currency), accountIds, total);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public BatchWithdrawalResult settleWithdrawals(WithdrawalBatch batch) {
        long bankId = batch.bankId();
        long[] accountIds = batch.accountIds();
        long[] amounts = batch.amountsMinor();
        int n = accountIds.length;
        long reserveId = accountService.cashReserveOf(bankId);
        LiquidityPort port = liquidityPort.getIfAvailable(() -> NoLiquidityPort.INSTANCE);

        // (1) one lock statement, ascending id, over customers, reserve and the port's bank accounts
        TreeSet<Long> lockSet = new TreeSet<>(port.withdrawalLockSet(bankId));
        lockSet.add(reserveId);
        lockSet.addAll(shards.ids(bankId));
        for (long id : accountIds) {
            lockSet.add(id);
        }
        long[] lockIds = lockSet.stream().mapToLong(Long::longValue).toArray();
        List<BalanceRow> locked = lockRows(lockIds);
        if (accounts.countCustomerAccounts(accountIds, bankId, batch.currency().getCurrencyCode()) != n) {
            throw new InvalidEntryException("every account must be a " + batch.currency().getCurrencyCode()
                    + " customer deposit account of bank " + bankId);
        }

        // rows come back in the order of lockIds, which is sorted and complete
        long[] balancesAfter = new long[n];
        for (int i = 0; i < n; i++) {
            balancesAfter[i] = locked.get(Arrays.binarySearch(lockIds, accountIds[i])).balanceMinor();
        }
        long reserve = reserveOf(reserveId);
        BatchOutcome[] outcomes = new BatchOutcome[n];

        // (2) a failed bank or a closed gate posts nothing
        boolean failed = port.isFailed(bankId);
        if (failed || port.isWithdrawalGateClosed(bankId)) {
            Arrays.fill(outcomes, failed ? BatchOutcome.REJECTED_BANK_FAILED : BatchOutcome.REJECTED_GATE_CLOSED);
            return new BatchWithdrawalResult(outcomes, balancesAfter, 0, 0L, 0, failed, reserve);
        }

        // a sharded reserve is consolidated first, so the rest of the batch sees all the cash on the primary
        if (shards.sweep(bankId, reserveId, "reserve-sweep-batch:" + batch.journalKeyPrefix(), batch.createdBy())) {
            reserve = reserveOf(reserveId);
        }

        // (3) request positions that have the funds, in priority (array) order
        int[] pending = new int[n];
        int size = 0;
        for (int i = 0; i < n; i++) {
            if (amounts[i] > balancesAfter[i]) {
                outcomes[i] = BatchOutcome.REJECTED_INSUFFICIENT_FUNDS;
            } else {
                pending[size++] = i;
            }
        }

        // (4) pay what the reserve covers, raise cash for the rest
        Settlement settlement = new Settlement(batch, reserveId, accountIds, amounts, balancesAfter, outcomes);
        int head = 0;
        int iteration = 0;
        while (head < size) {
            reserve = reserveOf(reserveId);
            int end = longestPrefix(pending, head, size, amounts, reserve);
            if (end > head) {
                settlement.flush(pending, head, end, reserve);
                head = end;
                continue;
            }
            long cap = port.raisableCash(bankId);
            long budget = cap > Long.MAX_VALUE - reserve ? Long.MAX_VALUE : reserve + cap;
            // if even one request is beyond the capacity, raiseCash decides exactly as for a single withdrawal
            end = Math.max(longestPrefix(pending, head, size, amounts, budget), head + 1);
            long needed = 0L;
            for (int i = head; i < end; i++) {
                needed = Math.addExact(needed, amounts[pending[i]]);
            }
            LiquidityResult raised = port.raiseCash(bankId, new Money(needed - reserve, batch.currency()),
                    batch.journalKeyPrefix() + "wf" + iteration, batch.createdBy(), batch.simRunId(),
                    batch.simTime());
            iteration++;
            if (raised == LiquidityResult.UNSUPPORTED) {
                throw new InsufficientLiquidityException(bankId, accountIds[pending[head]]);
            }
            failed = raised == LiquidityResult.BANK_FAILED || port.isFailed(bankId);
            if (raised == LiquidityResult.RAISED) {
                long reserveAfterRaise = reserveOf(reserveId);
                // insolvent: the batch that was raised for is still paid (M2 rule)
                long required = failed ? needed : amounts[pending[head]];
                if (reserveAfterRaise < required) {
                    throw new IllegalStateException("liquidity port reported RAISED but the reserve of bank " + bankId
                            + " is still too low");
                }
                if (failed) {
                    settlement.flush(pending, head, end, reserveAfterRaise);
                    head = end;
                }
            }
            if (failed) {
                for (int i = head; i < size; i++) {
                    outcomes[pending[i]] = BatchOutcome.REJECTED_BANK_FAILED;
                }
                break;
            }
        }
        return new BatchWithdrawalResult(outcomes, balancesAfter, settlement.count, settlement.minor, iteration,
                failed, reserveOf(reserveId));
    }

    @Override
    @Transactional(readOnly = true)
    public long[] balancesOf(long[] accountIds) {
        List<Long> found = balances.balancesOf(accountIds);
        long[] result = new long[accountIds.length];
        for (int i = 0; i < result.length; i++) {
            Long balance = found.get(i);
            if (balance == null) {
                throw new AccountNotFoundException(accountIds[i]);
            }
            result[i] = balance;
        }
        return result;
    }

    @Override
    @Transactional
    public void refreshStatistics() {
        balances.analyzeLedgerTables();
    }

    /** Re-reads the reserve under the lock this transaction already holds. */
    private long reserveOf(long reserveId) {
        AccountBalance reserve = ledger.lockBalances(Set.of(reserveId)).get(reserveId);
        return reserve.balance().amountMinor();
    }

    /** End (exclusive) of the longest run from {@code head} whose amounts sum to at most {@code limit}. */
    private static int longestPrefix(int[] pending, int head, int size, long[] amounts, long limit) {
        long left = limit;
        int end = head;
        while (end < size && amounts[pending[end]] <= left) {
            left -= amounts[pending[end]];
            end++;
        }
        return end;
    }

    /** Ascending-id locked rows; every requested id must exist. */
    private List<BalanceRow> lockRows(long[] sortedIds) {
        List<BalanceRow> rows = balances.lockForUpdateAny(sortedIds);
        if (rows.size() != sortedIds.length) {
            for (int i = 0; i < sortedIds.length; i++) {
                if (i >= rows.size() || rows.get(i).accountId() != sortedIds[i]) {
                    throw new AccountNotFoundException(sortedIds[i]);
                }
            }
        }
        return rows;
    }

    private void insertEntries(long[] entryIds, long bankId, Long simRunId, EntryKind kind, String[] keys,
                               Long simTime, String createdBy, String keyPrefix) {
        try {
            journal.insertEntries(entryIds, bankId, simRunId, kind, keys, simTime, createdBy);
        } catch (DuplicateKeyException e) {
            // the database does not say which key of the batch collided in a portable way: report the namespace
            throw new DuplicateIdempotencyKeyException(keyPrefix + "*");
        }
    }

    /** Applies natural-sign deltas to distinct accounts and verifies every row against the locked values. */
    private void applyChecked(long[] sortedIds, long[] deltas, long[] expected) {
        List<BalanceRepository.UpdatedBalance> updated = balances.applyDeltas(sortedIds, deltas);
        if (updated.size() != sortedIds.length) {
            throw new IllegalStateException("updated " + updated.size() + " balances, expected " + sortedIds.length);
        }
        for (BalanceRepository.UpdatedBalance row : updated) {
            int i = Arrays.binarySearch(sortedIds, row.accountId());
            if (i < 0 || row.balanceMinor() != expected[i]) {
                throw new IllegalStateException("balance of account " + row.accountId() + " changed under lock");
            }
        }
    }

    /** The withdrawal flushes of one batch: posts them and keeps the aligned result arrays up to date. */
    private final class Settlement {

        private final WithdrawalBatch batch;
        private final long reserveId;
        private final long[] accountIds;
        private final long[] amounts;
        private final long[] balancesAfter;
        private final BatchOutcome[] outcomes;
        private int count;
        private long minor;

        Settlement(WithdrawalBatch batch, long reserveId, long[] accountIds, long[] amounts, long[] balancesAfter,
                   BatchOutcome[] outcomes) {
            this.batch = batch;
            this.reserveId = reserveId;
            this.accountIds = accountIds;
            this.amounts = amounts;
            this.balancesAfter = balancesAfter;
            this.outcomes = outcomes;
        }

        /** Settles {@code pending[from, to)}; {@code reserve} is the locked reserve balance before the flush. */
        void flush(int[] pending, int from, int to, long reserve) {
            int n = to - from;
            long[] entryIds = journal.nextEntryIds(n);
            String[] keys = new String[n];
            long[] postingEntries = new long[2 * n];
            long[] postingAccounts = new long[2 * n];
            long[] postingAmounts = new long[2 * n];
            long[] ids = new long[n + 1];
            long total = 0L;
            for (int i = 0; i < n; i++) {
                long accountId = accountIds[pending[from + i]];
                long amount = amounts[pending[from + i]];
                keys[i] = batch.journalKeyPrefix() + "w" + accountId;
                postingEntries[2 * i] = entryIds[i];
                postingAccounts[2 * i] = accountId;
                postingAmounts[2 * i] = amount;
                postingEntries[2 * i + 1] = entryIds[i];
                postingAccounts[2 * i + 1] = reserveId;
                postingAmounts[2 * i + 1] = -amount;
                ids[i] = accountId;
                total = Math.addExact(total, amount);
            }
            insertEntries(entryIds, batch.bankId(), batch.simRunId(), EntryKind.WITHDRAWAL, keys, batch.simTime(),
                    batch.createdBy(), batch.journalKeyPrefix());
            journal.insertPostings(postingEntries, postingAccounts, postingAmounts,
                    batch.currency().getCurrencyCode());

            // one delta per account, in ascending id order: every customer once, the reserve once with the total
            ids[n] = reserveId;
            Arrays.sort(ids);
            long[] deltas = new long[n + 1];
            long[] expected = new long[n + 1];
            for (int i = from; i < to; i++) {
                int request = pending[i];
                int at = Arrays.binarySearch(ids, accountIds[request]);
                balancesAfter[request] -= amounts[request];
                deltas[at] = -amounts[request];
                expected[at] = balancesAfter[request];
                outcomes[request] = BatchOutcome.SETTLED;
            }
            int reserveAt = Arrays.binarySearch(ids, reserveId);
            deltas[reserveAt] = -total;
            expected[reserveAt] = reserve - total;
            applyChecked(ids, deltas, expected);

            count += n;
            minor = Math.addExact(minor, total);
        }
    }
}
