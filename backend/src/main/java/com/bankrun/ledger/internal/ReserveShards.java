package com.bankrun.ledger.internal;

import com.bankrun.common.Money;
import com.bankrun.ledger.AccountBalance;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.EntryKind;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.NewEntry;
import com.bankrun.ledger.NewPosting;
import com.bankrun.ledger.internal.persistence.AccountRepository;
import com.bankrun.ledger.internal.persistence.BalanceRepository;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cash moves between the primary reserve and its shards, always as journal entries. Everything that needs the whole
 * reserve (waterfall, failure, batch) first sweeps the shards into the primary while holding every reserve row.
 */
@Component
class ReserveShards {

    private final LedgerService ledger;
    private final AccountRepository accounts;
    private final BalanceRepository balances;

    ReserveShards(LedgerService ledger, AccountRepository accounts, BalanceRepository balances) {
        this.ledger = ledger;
        this.accounts = accounts;
        this.balances = balances;
    }

    /** Shard account ids (primary excluded); empty for a bank that was never sharded. */
    List<Long> ids(long bankId) {
        return accounts.findShardIds(bankId);
    }

    /**
     * Moves all shard cash into the primary. Locks the primary and the shards (a no-op if already held).
     * Returns whether anything moved.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean sweep(long bankId, long primaryId, String journalKey, String createdBy) {
        List<Long> shardIds = ids(bankId);
        if (shardIds.isEmpty()) {
            return false;
        }
        Set<Long> lockSet = new LinkedHashSet<>(shardIds);
        lockSet.add(primaryId);
        Map<Long, AccountBalance> locked = ledger.lockBalances(lockSet);

        List<NewPosting> postings = new ArrayList<>();
        Money total = null;
        for (Long id : shardIds) {
            Money balance = locked.get(id).balance();
            if (balance.isPositive()) {
                postings.add(new NewPosting(id, balance.negate()));
                total = total == null ? balance : total.plus(balance);
            }
        }
        if (total != null) {
            postings.add(new NewPosting(primaryId, total));
            ledger.post(new NewEntry(bankId, EntryKind.RESERVE_TRANSFER, journalKey, createdBy, postings, null, null));
        }
        return total != null;
    }

    /**
     * Creates the missing shards up to {@code shards} in total and gives each an equal part of the primary's cash
     * (the remainder stays on the primary). Nothing moves when a part would not cover {@code amount}, the request
     * that caused the rebalance. Call after {@link #sweep}, while holding the primary lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void spread(long bankId, long primaryId, Money amount, int shards, String journalKey,
                       String createdBy) {
        String currency = amount.currencyCode();
        List<Long> shardIds = new ArrayList<>(ids(bankId));
        for (int shardNo = shardIds.size() + 1; shardNo < shards; shardNo++) {
            long id = accounts.insertReserveShard(bankId, shardNo, currency);
            balances.insert(id, currency, AccountType.CASH_RESERVE.normalSign(),
                    AccountType.CASH_RESERVE.allowNegative());
            shardIds.add(id);
        }
        // after reserve-shards was lowered, the extra rows stay empty: no fast path would ever use them
        shardIds = shardIds.subList(0, Math.min(shardIds.size(), shards - 1));
        if (shardIds.isEmpty()) {
            return;
        }
        Money primary = ledger.lockBalances(Set.of(primaryId)).get(primaryId).balance();
        long share = primary.amountMinor() / (shardIds.size() + 1);
        if (share < amount.amountMinor()) {
            return;
        }
        Money part = Money.of(share, currency);
        List<NewPosting> postings = new ArrayList<>();
        for (Long id : shardIds) {
            postings.add(new NewPosting(id, part));
        }
        postings.add(new NewPosting(primaryId,
                Money.of(Math.multiplyExact(share, (long) shardIds.size()), currency).negate()));
        ledger.post(new NewEntry(bankId, EntryKind.RESERVE_TRANSFER, journalKey, createdBy, postings, null, null));
    }
}
