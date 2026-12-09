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
import com.bankrun.ledger.NewEntry;
import com.bankrun.ledger.NewPosting;
import com.bankrun.ledger.PostedEntry;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalSettled;
import com.bankrun.ledger.internal.persistence.AccountRepository;
import com.bankrun.ledger.internal.persistence.AccountRow;
import com.bankrun.ledger.internal.persistence.WithdrawalRequestRepository;
import com.bankrun.ledger.internal.persistence.WithdrawalRequestRow;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    private final LedgerService ledger;
    private final AccountService accountService;
    private final AccountRepository accounts;
    private final WithdrawalRequestRepository requests;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;

    DefaultWithdrawalService(LedgerService ledger, AccountService accountService, AccountRepository accounts,
                             WithdrawalRequestRepository requests, ApplicationEventPublisher events,
                             PlatformTransactionManager transactionManager) {
        this.ledger = ledger;
        this.accountService = accountService;
        this.accounts = accounts;
        this.requests = requests;
        this.events = events;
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

        Map<Long, AccountBalance> locked = ledger.lockBalances(List.of(account.id(), reserveId));

        // another transaction may have committed the same key while we waited for the lock
        Optional<WithdrawalRequestRow> raced = requests.findByKey(key);
        if (raced.isPresent()) {
            return replayOrReject(raced.get(), command);
        }

        Money customerBalance = locked.get(account.id()).balance();
        Money reserveBalance = locked.get(reserveId).balance();
        switch (WithdrawalDecision.decide(customerBalance, reserveBalance, amount)) {
            case REJECT_INSUFFICIENT_FUNDS -> {
                return toResult(requests.insertRejected(account.id(), amount.amountMinor(), account.currency(), key,
                        RejectReason.INSUFFICIENT_FUNDS), false);
            }
            case LIQUIDITY_SHORTFALL -> throw new InsufficientLiquidityException(account.bankId(), account.id());
            case APPROVE -> {
                PostedEntry entry = ledger.post(NewEntry.of(account.bankId(), EntryKind.WITHDRAWAL,
                        JOURNAL_KEY_PREFIX + key, command.requestedBy(),
                        new NewPosting(account.id(), amount),
                        new NewPosting(reserveId, amount.negate())));
                Money customerAfter = entry.balancesAfter().get(account.id());
                WithdrawalRequestRow row = requests.insertSettled(account.id(), amount.amountMinor(),
                        account.currency(), key, entry.entryId(), customerAfter.amountMinor());
                events.publishEvent(new WithdrawalSettled(row.id(), account.bankId(), account.id(), entry.entryId(),
                        amount.amountMinor(), account.currency(), row.settledAt()));
                return toResult(row, false);
            }
        }
        throw new IllegalStateException("unreachable");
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
