package com.bankrun.ledger.internal;

import com.bankrun.common.CurrencyMismatchException;
import com.bankrun.common.Money;
import com.bankrun.ledger.AccountBalance;
import com.bankrun.ledger.AccountNotFoundException;
import com.bankrun.ledger.AccountNotWithdrawableException;
import com.bankrun.ledger.AccountService;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.DuplicateIdempotencyKeyException;
import com.bankrun.ledger.EntryKind;
import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InsufficientLiquidityException;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.LiquidityPort;
import com.bankrun.ledger.LiquidityResult;
import com.bankrun.ledger.NewEntry;
import com.bankrun.ledger.NewPosting;
import com.bankrun.ledger.PostedEntry;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalGateClosedException;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalSettled;
import com.bankrun.ledger.internal.persistence.AccountRepository;
import com.bankrun.ledger.internal.persistence.AccountRow;
import com.bankrun.ledger.internal.persistence.BalanceRepository;
import com.bankrun.ledger.internal.persistence.JournalRepository;
import com.bankrun.ledger.internal.persistence.WithdrawalRequestRepository;
import com.bankrun.ledger.internal.persistence.WithdrawalRequestRow;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Currency;
import java.util.concurrent.locks.LockSupport;
import java.util.HashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idempotent withdrawals (M1 plan D6/D7/D10/D11). Deliberately NOT {@code @Transactional}: a duplicate key
 * aborts the PostgreSQL transaction, so the same-key fallback must run in a fresh transaction after the failed
 * one has rolled back. Result objects are always mapped from the persisted row, so an original result and a
 * replay differ only in {@code replayed}.
 *
 * <p>Same-key race: both callers pass the fast path; both lock (customer, reserve) in id order, so same-account
 * callers serialize on the lock and the second sees the committed row in the post-lock re-check. Callers on
 * different accounts do not share the customer lock; the loser fails on a unique constraint (withdrawal_request
 * or journal_entry key), its transaction rolls back and it replays or rejects the winner's row.
 */
@Service
class DefaultWithdrawalService implements WithdrawalService {

    private static final String JOURNAL_KEY_PREFIX = "withdrawal:";
    /**
     * Namespace of the journal keys derived for the liquidity waterfall ({@code "waterfall:" + clientKey + step}).
     * Client keys reach the journal only behind {@code withdrawal:}, {@code deposit:} or {@code capital:}, so no
     * client key can produce a key starting with {@code waterfall:}; the step suffix (":l1", ":cb", ...) holds no
     * further colon, so the (clientKey, step) pair is recoverable from the last colon: distinct pairs never collide.
     */
    static final String WATERFALL_KEY_PREFIX = "waterfall:";

    private static final long OPTIMISTIC_BUDGET_NANOS = 5_000_000_000L;

    private final LedgerService ledger;
    private final AccountService accountService;
    private final AccountRepository accounts;
    private final WithdrawalRequestRepository requests;
    private final ApplicationEventPublisher events;
    private final ObjectProvider<LiquidityPort> liquidityPort;
    private final TransactionTemplate tx;

    private final ReserveShards shards;
    private final BalanceRepository balances;
    private final JournalRepository journal;
    private final ReserveStrategy strategy;
    private final int shardCount;
    private final int maxRetries;
    private final Counter conflicts;
    private final Counter fallbacks;

    DefaultWithdrawalService(LedgerService ledger, AccountService accountService, AccountRepository accounts,
                             WithdrawalRequestRepository requests, ApplicationEventPublisher events,
                             ObjectProvider<LiquidityPort> liquidityPort,
                             PlatformTransactionManager transactionManager, ReserveShards shards,
                             BalanceRepository balances, JournalRepository journal, MeterRegistry meters,
                             @Value("${bankrun.ledger.reserve-strategy:PESSIMISTIC}") ReserveStrategy strategy,
                             @Value("${bankrun.ledger.reserve-shards:16}") int shardCount,
                             @Value("${bankrun.ledger.reserve-max-retries:10}") int maxRetries) {
        if (shardCount < 1 || shardCount > 256 || maxRetries < 0) {
            throw new IllegalArgumentException("reserve-shards must be 1..256 and reserve-max-retries >= 0");
        }
        this.shards = shards;
        this.balances = balances;
        this.journal = journal;
        this.strategy = strategy;
        this.shardCount = shardCount;
        this.maxRetries = maxRetries;
        this.conflicts = meters.counter("bankrun.ledger.optimistic.conflicts");
        this.fallbacks = meters.counter("bankrun.ledger.fastpath.fallbacks");
        this.ledger = ledger;
        this.accountService = accountService;
        this.accounts = accounts;
        this.requests = requests;
        this.events = events;
        this.liquidityPort = liquidityPort;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override
    public WithdrawalResult withdraw(WithdrawalCommand command) {
        String key = command.idempotencyKey();
        IdempotencyKeys.validate(key);

        Optional<WithdrawalRequestRow> existing = requests.findByKey(key);
        if (existing.isPresent()) {
            return replayOrReject(existing.get(), command);
        }
        try {
            WithdrawalResult fast = fastPath(command);
            return fast != null ? fast : tx.execute(status -> attempt(command));
        } catch (DuplicateKeyException | DuplicateIdempotencyKeyException e) {
            // the failed transaction has rolled back; look the winner up in a fresh one
            Optional<WithdrawalRequestRow> winner = tx.execute(status -> requests.findByKey(key));
            if (winner == null || winner.isEmpty()) {
                // the key is held by a ledger entry that is not a withdrawal request (journal namespace)
                throw new IdempotencyKeyReusedException(key);
            }
            return replayOrReject(winner.get(), command);
        }
    }

    /**
     * M5 fast path for the plain approve case: it locks neither the treasury accounts nor (optimistic) the reserve
     * up front. Null means "not applicable, nothing was written" and the caller runs {@link #attempt}. A bank is
     * only failed by a transaction holding every reserve row, so the status check made while this transaction holds
     * its own reserve row lock cannot be stale.
     */
    private WithdrawalResult fastPath(WithdrawalCommand command) {
        WithdrawalResult result = switch (strategy) {
            case PESSIMISTIC -> null;
            case SHARDED -> tx.execute(status -> sharded(command));
            case OPTIMISTIC -> retryingOptimistic(command);
        };
        if (result == null && strategy != ReserveStrategy.PESSIMISTIC) {
            fallbacks.increment();
        }
        return result;
    }

    private WithdrawalResult sharded(WithdrawalCommand command) {
        AccountRow account = withdrawableAccount(command);
        int shardNo = (int) Math.floorMod(account.id(), (long) shardCount);
        Optional<Long> shard = accounts.findReserveShard(account.bankId(), shardNo);
        if (shard.isEmpty()) {
            return null;
        }
        Map<Long, AccountBalance> locked = ledger.lockBalances(Set.of(account.id(), shard.get()));
        Optional<WithdrawalRequestRow> raced = requests.findByKey(command.idempotencyKey());
        if (raced.isPresent()) {
            return replayOrReject(raced.get(), command);
        }
        if (isBlocked(account.bankId())
                || WithdrawalDecision.decide(locked.get(account.id()).balance(), locked.get(shard.get()).balance(),
                        command.amount()) != WithdrawalDecision.Outcome.APPROVE) {
            return null;
        }
        return settle(account, shard.get(), command);
    }

    private WithdrawalResult retryingOptimistic(WithdrawalCommand command) {
        long deadline = System.nanoTime() + OPTIMISTIC_BUDGET_NANOS;
        for (int retry = 0; ; retry++) {
            try {
                return tx.execute(status -> optimistic(command));
            } catch (ReserveVersionConflict | PessimisticLockingFailureException e) {
                conflicts.increment();
                if (retry >= maxRetries || System.nanoTime() >= deadline) {
                    throw new CannotAcquireLockException("cash reserve contention after " + retry + " retries", e);
                }
                backOff(retry, command.idempotencyKey());
            }
        }
    }

    /** Growing pause with a per-request offset taken from the key, so losers do not collide again in step. */
    private static void backOff(int retry, String key) {
        long millis = Math.min(retry + 1, 10) * 2L + Math.floorMod(key.hashCode() + retry, 8);
        LockSupport.parkNanos(millis * 1_000_000L);
    }

    private WithdrawalResult optimistic(WithdrawalCommand command) {
        String key = command.idempotencyKey();
        Money amount = command.amount();
        AccountRow account = withdrawableAccount(command);
        long reserveId = accountService.cashReserveOf(account.bankId());
        BalanceRepository.Versioned reserve = balances.findVersioned(reserveId).orElseThrow();
        if (isBlocked(account.bankId())) {
            return null;
        }
        Map<Long, AccountBalance> locked = ledger.lockBalances(Set.of(account.id()));
        Optional<WithdrawalRequestRow> raced = requests.findByKey(key);
        if (raced.isPresent()) {
            return replayOrReject(raced.get(), command);
        }
        if (WithdrawalDecision.decide(locked.get(account.id()).balance(),
                Money.of(reserve.balanceMinor(), account.currency()), amount) != WithdrawalDecision.Outcome.APPROVE) {
            return null;
        }

        // the same entry ledger.post would write, except that the contended reserve row is updated last
        JournalRepository.InsertedEntry entry;
        try {
            entry = journal.insertEntry(account.bankId(), EntryKind.WITHDRAWAL, JOURNAL_KEY_PREFIX + key,
                    command.requestedBy(), null, null);
        } catch (DuplicateKeyException e) {
            throw new DuplicateIdempotencyKeyException(JOURNAL_KEY_PREFIX + key);
        }
        journal.insertPosting(entry.id(), account.id(), amount.amountMinor(), account.currency());
        journal.insertPosting(entry.id(), reserveId, amount.negate().amountMinor(), account.currency());
        long customerAfter = balances.applyDelta(account.id(), -amount.amountMinor());
        WithdrawalRequestRow row = requests.insertSettled(account.id(), amount.amountMinor(), account.currency(),
                key, entry.id(), customerAfter);
        // never wait for the reserve while holding the customer: every other path locks in the opposite order
        balances.lockNoWait(reserveId);
        if (!balances.applyDeltaIfVersion(reserveId, -amount.amountMinor(), reserve.version())
                || isBlocked(account.bankId())) {
            throw new ReserveVersionConflict();
        }
        publishSettled(row, account, entry.id());
        return toResult(row, false);
    }

    private boolean isBlocked(long bankId) {
        LiquidityPort port = liquidityPort.getIfAvailable(() -> NoLiquidityPort.INSTANCE);
        return port.isFailed(bankId) || port.isWithdrawalGateClosed(bankId);
    }

    private AccountRow withdrawableAccount(WithdrawalCommand command) {
        Money amount = command.amount();
        AccountRow account = accounts.find(command.accountId())
                .orElseThrow(() -> new AccountNotFoundException(command.accountId()));
        if (account.type() != AccountType.CUSTOMER_DEPOSIT) {
            throw new AccountNotWithdrawableException(account.id(), account.type());
        }
        if (!account.currency().equals(amount.currencyCode())) {
            throw new CurrencyMismatchException(Currency.getInstance(account.currency()), amount.currency());
        }
        return account;
    }

    /** The pessimistic path: every reserve row and the treasury accounts are locked before anything is decided. */
    private WithdrawalResult attempt(WithdrawalCommand command) {
        String key = command.idempotencyKey();

        AccountRow account = withdrawableAccount(command);
        long bankId = account.bankId();
        long reserveId = accountService.cashReserveOf(bankId);

        LiquidityPort port = liquidityPort.getIfAvailable(() -> NoLiquidityPort.INSTANCE);
        // one lock statement (ORDER BY account_id FOR UPDATE) over customer, reserve(s) and the port's bank accounts
        Set<Long> lockIds = new LinkedHashSet<>();
        lockIds.add(account.id());
        lockIds.add(reserveId);
        lockIds.addAll(shards.ids(bankId));
        lockIds.addAll(port.withdrawalLockSet(bankId));
        Map<Long, AccountBalance> locked = new HashMap<>(ledger.lockBalances(lockIds));

        // another transaction may have committed the same key while we waited for the lock
        Optional<WithdrawalRequestRow> raced = requests.findByKey(key);
        if (raced.isPresent()) {
            return replayOrReject(raced.get(), command);
        }

        Money amount = command.amount();
        // shard cash is only needed when this request would be paid and the primary or its own shard is short
        boolean payable = !isBlocked(bankId) && locked.get(account.id()).balance().isGreaterThanOrEqualTo(amount);
        boolean rebalance = payable && (!locked.get(reserveId).balance().isGreaterThanOrEqualTo(amount)
                || strategy == ReserveStrategy.SHARDED && ownShardIsShort(account, amount));
        if (rebalance && shards.sweep(bankId, reserveId, "reserve-sweep:" + key, command.requestedBy())) {
            locked.put(reserveId, ledger.lockBalances(Set.of(reserveId)).get(reserveId));
        }

        WithdrawalResult result = decide(command, account, reserveId, port, locked);

        if (rebalance && strategy == ReserveStrategy.SHARDED && !port.isFailed(bankId)) {
            shards.spread(bankId, reserveId, amount, shardCount, "reserve-spread:" + key, command.requestedBy());
        }
        return result;
    }

    /** Called with the shard rows already locked by this transaction. */
    private boolean ownShardIsShort(AccountRow account, Money amount) {
        int shardNo = (int) Math.floorMod(account.id(), (long) shardCount);
        return accounts.findReserveShard(account.bankId(), shardNo)
                .map(id -> !ledger.balanceOf(id).balance().isGreaterThanOrEqualTo(amount))
                .orElse(true);
    }

    private WithdrawalResult decide(WithdrawalCommand command, AccountRow account, long reserveId,
                                    LiquidityPort port, Map<Long, AccountBalance> locked) {
        String key = command.idempotencyKey();
        Money amount = command.amount();
        if (port.isFailed(account.bankId())) {
            return rejected(account, amount, key, RejectReason.BANK_FAILED);
        }
        if (port.isWithdrawalGateClosed(account.bankId())) {
            // thrown, not stored: the transaction rolls back and a later retry with this key is a fresh attempt
            throw new WithdrawalGateClosedException(account.bankId(), account.id());
        }

        Money customerBalance = locked.get(account.id()).balance();
        Money reserveBalance = locked.get(reserveId).balance();
        switch (WithdrawalDecision.decide(customerBalance, reserveBalance, amount)) {
            case REJECT_INSUFFICIENT_FUNDS -> {
                return rejected(account, amount, key, RejectReason.INSUFFICIENT_FUNDS);
            }
            case LIQUIDITY_SHORTFALL -> {
                Money shortfall = amount.minus(reserveBalance);
                LiquidityResult raised = port.raiseCash(account.bankId(), shortfall, WATERFALL_KEY_PREFIX + key,
                        command.requestedBy());
                switch (raised) {
                    case UNSUPPORTED -> throw new InsufficientLiquidityException(account.bankId(), account.id());
                    case BANK_FAILED -> {
                        return rejected(account, amount, key, RejectReason.BANK_FAILED);
                    }
                    case RAISED -> {
                        Money reserveAfter = ledger.balanceOf(reserveId).balance();
                        if (!reserveAfter.isGreaterThanOrEqualTo(amount)) {
                            throw new IllegalStateException("liquidity port reported RAISED but the reserve of bank "
                                    + account.bankId() + " is still below the withdrawal amount");
                        }
                        return settle(account, reserveId, command);
                    }
                }
                throw new IllegalStateException("unreachable");
            }
            case APPROVE -> {
                return settle(account, reserveId, command);
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private WithdrawalResult rejected(AccountRow account, Money amount, String key, RejectReason reason) {
        return toResult(requests.insertRejected(account.id(), amount.amountMinor(), account.currency(), key, reason),
                false);
    }

    private WithdrawalResult settle(AccountRow account, long reserveId, WithdrawalCommand command) {
        Money amount = command.amount();
        PostedEntry entry = ledger.post(NewEntry.of(account.bankId(), EntryKind.WITHDRAWAL,
                JOURNAL_KEY_PREFIX + command.idempotencyKey(), command.requestedBy(),
                new NewPosting(account.id(), amount),
                new NewPosting(reserveId, amount.negate())));
        Money customerAfter = entry.balancesAfter().get(account.id());
        WithdrawalRequestRow row = requests.insertSettled(account.id(), amount.amountMinor(),
                account.currency(), command.idempotencyKey(), entry.entryId(), customerAfter.amountMinor());
        publishSettled(row, account, entry.entryId());
        return toResult(row, false);
    }

    private void publishSettled(WithdrawalRequestRow row, AccountRow account, long entryId) {
        events.publishEvent(new WithdrawalSettled(row.id(), account.bankId(), account.id(), entryId,
                row.amountMinor(), account.currency(), row.settledAt()));
    }

    private WithdrawalResult replayOrReject(WithdrawalRequestRow row, WithdrawalCommand command) {
        Money amount = command.amount();
        if (row.accountId() != command.accountId() || row.amountMinor() != amount.amountMinor()
                || !row.currency().equals(amount.currencyCode())) {
            throw new IdempotencyKeyReusedException(command.idempotencyKey());
        }
        return toResult(row, true);
    }

    private static WithdrawalResult toResult(WithdrawalRequestRow row, boolean replayed) {
        Money balanceAfter = row.balanceAfterMinor() == null ? null
                : Money.of(row.balanceAfterMinor(), row.currency());
        return new WithdrawalResult(row.id(), row.accountId(), Money.of(row.amountMinor(), row.currency()),
                row.status(), row.rejectReason(), row.journalEntryId(), balanceAfter, row.requestedAt(),
                row.settledAt(), replayed);
    }
}
