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
import com.bankrun.ledger.internal.persistence.WithdrawalRequestRepository;
import com.bankrun.ledger.internal.persistence.WithdrawalRequestRow;
import java.util.Currency;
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

    private final LedgerService ledger;
    private final AccountService accountService;
    private final AccountRepository accounts;
    private final WithdrawalRequestRepository requests;
    private final ApplicationEventPublisher events;
    private final ObjectProvider<LiquidityPort> liquidityPort;
    private final TransactionTemplate tx;

    DefaultWithdrawalService(LedgerService ledger, AccountService accountService, AccountRepository accounts,
                             WithdrawalRequestRepository requests, ApplicationEventPublisher events,
                             ObjectProvider<LiquidityPort> liquidityPort,
                             PlatformTransactionManager transactionManager) {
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
            return tx.execute(status -> attempt(command));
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

    private WithdrawalResult attempt(WithdrawalCommand command) {
        String key = command.idempotencyKey();
        Money amount = command.amount();

        AccountRow account = accounts.find(command.accountId())
                .orElseThrow(() -> new AccountNotFoundException(command.accountId()));
        if (account.type() != AccountType.CUSTOMER_DEPOSIT) {
            throw new AccountNotWithdrawableException(account.id(), account.type());
        }
        if (!account.currency().equals(amount.currencyCode())) {
            throw new CurrencyMismatchException(Currency.getInstance(account.currency()), amount.currency());
        }
        long reserveId = accountService.cashReserveOf(account.bankId());

        LiquidityPort port = liquidityPort.getIfAvailable(() -> NoLiquidityPort.INSTANCE);
        // one lock statement (ORDER BY account_id FOR UPDATE) over customer, reserve and the port's bank accounts
        Set<Long> lockIds = new LinkedHashSet<>();
        lockIds.add(account.id());
        lockIds.add(reserveId);
        lockIds.addAll(port.withdrawalLockSet(account.bankId()));
        Map<Long, AccountBalance> locked = ledger.lockBalances(lockIds);

        // another transaction may have committed the same key while we waited for the lock
        Optional<WithdrawalRequestRow> raced = requests.findByKey(key);
        if (raced.isPresent()) {
            return replayOrReject(raced.get(), command);
        }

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
        events.publishEvent(new WithdrawalSettled(row.id(), account.bankId(), account.id(), entry.entryId(),
                amount.amountMinor(), account.currency(), row.settledAt()));
        return toResult(row, false);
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
