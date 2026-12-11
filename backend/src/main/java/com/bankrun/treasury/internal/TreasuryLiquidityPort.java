package com.bankrun.treasury.internal;

import com.bankrun.common.Money;
import com.bankrun.ledger.AccountBalance;
import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.LiquidityPort;
import com.bankrun.ledger.LiquidityResult;
import com.bankrun.ledger.NewEntry;
import com.bankrun.ledger.NewPosting;
import com.bankrun.treasury.BankFailed;
import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.FailureReason;
import com.bankrun.treasury.internal.PlannedEntry.Leg;
import com.bankrun.treasury.internal.persistence.BankTreasuryRepository;
import com.bankrun.treasury.internal.persistence.BankTreasuryRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Treasury side of the ledger's {@link LiquidityPort}: executes the {@link WaterfallPlanner} plan inside the
 * withdrawal transaction and runs the failure state machine.
 *
 * <p>Lock protocol (M2 plan D2): the ledger has already locked customer, reserve and the lock set returned here in
 * one ascending-id statement. This class only locks and posts accounts inside that set (re-locking a held row is a
 * no-op), and takes the {@code bank_treasury} row last.
 */
@Component
class TreasuryLiquidityPort implements LiquidityPort {

    private final BankTreasuryRepository treasury;
    private final LedgerService ledger;
    private final AssetClassCatalog catalog;
    private final ApplicationEventPublisher events;

    TreasuryLiquidityPort(BankTreasuryRepository treasury, LedgerService ledger, AssetClassCatalog catalog,
                          ApplicationEventPublisher events) {
        this.treasury = treasury;
        this.ledger = ledger;
        this.catalog = catalog;
        this.events = events;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Set<Long> withdrawalLockSet(long bankId) {
        return treasury.findByBankId(bankId).map(r -> Set.copyOf(bankLevelIds(r).values())).orElse(Set.of());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean isFailed(long bankId) {
        // status only changes inside transactions holding the balance locks we hold now, so a plain read is exact
        return treasury.findByBankId(bankId).map(r -> r.status() == BankStatus.FAILED).orElse(false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean isWithdrawalGateClosed(long bankId) {
        return treasury.findByBankId(bankId).map(BankTreasuryRow::withdrawalGateClosed).orElse(false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public long raisableCash(long bankId) {
        Optional<BankTreasuryRow> found = treasury.findByBankId(bankId);
        if (found.isEmpty()) {
            return 0L;
        }
        Map<AccountType, Long> ids = bankLevelIds(found.get());
        Map<Long, AccountBalance> locked = ledger.lockBalances(new LinkedHashSet<>(ids.values()));
        // locked like raiseCash does, so the CB lever cannot change between this estimate and the raise
        BankTreasuryRow row = treasury.lockSet(bankId).orElseThrow();
        if (row.status() == BankStatus.FAILED) {
            return 0L;
        }
        return raisable(waterfallInput(0L, row, ids, locked));
    }

    /**
     * What the planner can raise from the sheet of {@code sheet} (its need is ignored): the proceeds of a plan for
     * more than the assets can ever yield. Any need up to this amount is covered, because a smaller need never sells
     * or borrows more at any step, so it never encumbers more loans (property-tested).
     */
    static long raisable(WaterfallInput sheet) {
        long everything = Math.addExact(Math.addExact(sheet.hqlaL1(), sheet.hqlaL2a()),
                Math.addExact(Math.multiplyExact(2L, sheet.loans()), 1L));
        return WaterfallPlanner.plan(new WaterfallInput(everything, sheet.hqlaL1(), sheet.hqlaL2a(), sheet.loans(),
                sheet.cbOutstanding(), sheet.cbEnabled(), sheet.cbPenaltyRate(), sheet.l1Discount(),
                sheet.l2aDiscount(), sheet.loansDiscount(), sheet.loansCbHaircut())).raisedMinor();
    }

    private WaterfallInput waterfallInput(long need, BankTreasuryRow row, Map<AccountType, Long> ids,
                                          Map<Long, AccountBalance> locked) {
        AssetClass loansClass = catalog.get("LOANS");
        return new WaterfallInput(
                need,
                balance(locked, ids, AccountType.HQLA_L1),
                balance(locked, ids, AccountType.HQLA_L2A),
                balance(locked, ids, AccountType.LOANS),
                balance(locked, ids, AccountType.CB_BORROWING),
                row.cbFacilityEnabled(),
                row.cbPenaltyRate(),
                catalog.get("HQLA_L1").fireSaleDiscount(),
                catalog.get("HQLA_L2A").fireSaleDiscount(),
                loansClass.fireSaleDiscount(),
                loansClass.cbHaircut());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public LiquidityResult raiseCash(long bankId, Money shortfall, String journalKeyPrefix, String createdBy) {
        return raiseCash(bankId, shortfall, journalKeyPrefix, createdBy, null, null);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public LiquidityResult raiseCash(long bankId, Money shortfall, String journalKeyPrefix, String createdBy,
                                     Long simRunId, Long simTime) {
        if (shortfall == null || !shortfall.isPositive()) {
            throw new IllegalArgumentException("shortfall must be positive");
        }
        Optional<BankTreasuryRow> found = treasury.findByBankId(bankId);
        if (found.isEmpty()) {
            return LiquidityResult.UNSUPPORTED;
        }
        BankTreasuryRow profile = found.get();
        if (!profile.currency().equals(shortfall.currencyCode())) {
            throw new IllegalArgumentException("shortfall currency does not match bank currency");
        }
        Map<AccountType, Long> ids = bankLevelIds(profile);
        ids.put(AccountType.CASH_RESERVE, profile.cashAccountId());

        // 1. all ids are already held by the caller: this is a no-op re-lock that gives fresh balances
        Map<Long, AccountBalance> locked = ledger.lockBalances(new LinkedHashSet<>(ids.values()));
        // 2. bank_treasury row last in the global lock order; re-read under the lock
        BankTreasuryRow row = treasury.lockSet(bankId).orElseThrow();
        if (row.status() == BankStatus.FAILED) {
            return LiquidityResult.BANK_FAILED;
        }

        WaterfallPlan plan = WaterfallPlanner.plan(waterfallInput(shortfall.amountMinor(), row, ids, locked));

        if (!plan.covers()) {
            // ILLIQUID: post nothing, the bank fails
            FailureReason reason = BankLifecycle.assess(false, 0L).orElseThrow();
            fail(bankId, reason, journalKeyPrefix);
            return LiquidityResult.BANK_FAILED;
        }

        for (PlannedEntry planned : plan.entries()) {
            List<NewPosting> postings = new ArrayList<>(planned.legs().size());
            for (Leg leg : planned.legs()) {
                postings.add(new NewPosting(ids.get(leg.account()),
                        new Money(leg.amountMinor(), shortfall.currency())));
            }
            ledger.post(new NewEntry(bankId, planned.kind(), journalKeyPrefix + planned.keySuffix(), createdBy,
                    postings, simRunId, simTime));
        }

        // net equity after the plan, from balances (EQUITY - FIRE_SALE_LOSS - CB_PENALTY_EXPENSE)
        Map<Long, AccountBalance> after = ledger.lockBalances(new LinkedHashSet<>(ids.values()));
        long netEquity = Math.subtractExact(
                Math.subtractExact(balance(after, ids, AccountType.EQUITY),
                        balance(after, ids, AccountType.FIRE_SALE_LOSS)),
                balance(after, ids, AccountType.CB_PENALTY_EXPENSE));
        Optional<FailureReason> failure = BankLifecycle.assess(true, netEquity);
        if (failure.isPresent()) {
            // INSOLVENT: the sales and this withdrawal settle, then the bank is closed (ADR-003)
            fail(bankId, failure.get(), journalKeyPrefix);
        }
        return LiquidityResult.RAISED;
    }

    private void fail(long bankId, FailureReason reason, String triggeredByKey) {
        BankLifecycle.transition(BankStatus.OPERATING, reason);
        Instant failedAt = treasury.markFailed(bankId, reason, triggeredByKey);
        events.publishEvent(new BankFailed(bankId, reason.name(), triggeredByKey, failedAt));
    }

    private static long balance(Map<Long, AccountBalance> locked, Map<AccountType, Long> ids, AccountType type) {
        return locked.get(ids.get(type)).balance().amountMinor();
    }

    /** The 7 bank-level accounts of the lock set (everything except the cash reserve). */
    private static Map<AccountType, Long> bankLevelIds(BankTreasuryRow r) {
        Map<AccountType, Long> ids = new EnumMap<>(AccountType.class);
        ids.put(AccountType.EQUITY, r.equityAccountId());
        ids.put(AccountType.HQLA_L1, r.hqlaL1AccountId());
        ids.put(AccountType.HQLA_L2A, r.hqlaL2aAccountId());
        ids.put(AccountType.LOANS, r.loansAccountId());
        ids.put(AccountType.CB_BORROWING, r.cbBorrowingAccountId());
        ids.put(AccountType.FIRE_SALE_LOSS, r.fireSaleLossAccountId());
        ids.put(AccountType.CB_PENALTY_EXPENSE, r.cbPenaltyAccountId());
        return ids;
    }
}
