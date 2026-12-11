package com.bankrun.simulation.internal.engine;

import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.ledger.BatchWithdrawalResult;
import com.bankrun.ledger.WithdrawalBatch;
import com.bankrun.simulation.RunSnapshotTaken;
import com.bankrun.simulation.internal.persistence.SimCustomerRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import com.bankrun.simulation.internal.persistence.SimRunRow;
import com.bankrun.simulation.internal.scenario.ScenarioJson;
import com.bankrun.simulation.internal.scenario.ScenarioParams;
import com.bankrun.treasury.BankStatus;
import com.bankrun.treasury.BulkBankCommand;
import com.bankrun.treasury.CreatedBulkBank;
import com.bankrun.treasury.LiquidityReport;
import com.bankrun.treasury.TreasuryService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.SplittableRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs one economic simulation on a virtual clock (M3 plan D10): one transaction for the setup, then one per tick
 * that has something to write. Nothing here reads the wall clock.
 */
@Component
public class RunEngine {

    private static final Logger log = LoggerFactory.getLogger(RunEngine.class);
    private static final int HOUR = 3600;

    private final SimRunRepository runs;
    private final SimCustomerRepository simCustomers;
    private final TreasuryService treasury;
    private final BatchLedgerService ledger;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;

    RunEngine(SimRunRepository runs, SimCustomerRepository simCustomers, TreasuryService treasury,
              BatchLedgerService ledger, ApplicationEventPublisher events,
              PlatformTransactionManager transactionManager) {
        this.runs = runs;
        this.simCustomers = simCustomers;
        this.treasury = treasury;
        this.ledger = ledger;
        this.events = events;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** The deposits measured at t=0, before any withdrawal. */
    public record RunSummary(long uninsuredMinor, long depositsMinor) {}

    /**
     * Executes a QUEUED run to its end. A failure marks the run ERROR; ticks already committed stay. Empty when the
     * run was not executed to the end.
     */
    public Optional<RunSummary> execute(long runId) {
        try {
            return run(runId);
        } catch (RuntimeException e) {
            log.error("Simulation run {} failed", runId, e);
            tx.executeWithoutResult(s -> runs.markError(runId));
            return Optional.empty();
        }
    }

    private Optional<RunSummary> run(long runId) {
        Session session = tx.execute(s -> setUp(runId));
        if (session == null) {
            return Optional.empty(); // no longer QUEUED
        }
        refreshStatistics(runId);
        for (int t = 0; t < session.clock.ticks() && !session.failed; t++) {
            tick(session, t);
        }
        tx.executeWithoutResult(s -> finish(session));
        return Optional.of(session.initial);
    }

    /**
     * The setup bulk-loaded ~n accounts and entries; stale statistics make the per-tick plans scan whole tables.
     * Only a speed hint, in its own transaction: a failure (a lock wait, a timeout) is logged, never fails the run.
     */
    private void refreshStatistics(long runId) {
        try {
            tx.executeWithoutResult(s -> ledger.refreshStatistics());
        } catch (RuntimeException e) {
            log.warn("Run {}: refreshing planner statistics failed, continuing without it", runId, e);
        }
    }

    private Session setUp(long runId) {
        if (!runs.markRunning(runId)) {
            return null;
        }
        SimRunRow row = runs.find(runId).orElseThrow();
        ScenarioParams params = ScenarioJson.parse(row.params());
        VirtualClock clock = new VirtualClock(row.tickSimSeconds(), row.durationSimSeconds());

        // fixed split order (D6): generator, behaviour, arrival
        SplittableRandom root = new SplittableRandom(row.seed());
        SplittableRandom gen = root.split();
        SplittableRandom behaviourRoot = root.split();
        SplittableRandom arrival = root.split();
        GeneratedCustomers customers = CustomerGenerator.generate(gen, row.customerCount());
        int n = customers.size();

        var sheet = params.balanceSheet();
        var policy = params.policy();
        long total = customers.total();
        CreatedBulkBank bank = treasury.createBulkBank(new BulkBankCommand("sim run " + runId,
                Currency.getInstance(params.currency()), share(total, sheet.cashRatio()),
                share(total, sheet.hqlaL1Ratio()), share(total, sheet.hqlaL2aRatio()),
                share(total, sheet.loansRatio()), customers.opening(), policy.depositInsuranceCapMinor(),
                policy.centralBankFacility().enabled(), policy.centralBankFacility().penaltyRate(),
                "sim:run:" + runId, "sim:" + runId + ":open:", runId));

        long[] accountIds = bank.depositAccountIds();
        Long[] ids = new Long[n];
        String[] segments = new String[n];
        Long[] opening = new Long[n];
        Integer[] degrees = new Integer[n];
        for (int i = 0; i < n; i++) {
            ids[i] = accountIds[i];
            segments[i] = Segment.fromCode(customers.segment()[i]).name();
            opening[i] = customers.opening()[i];
            degrees[i] = customers.degree()[i];
        }
        simCustomers.insertRunCustomers(bank.bankId(), runId, ids, segments, opening, degrees);
        runs.setBank(runId, bank.bankId());

        Session session = new Session(row, params, clock, bank, arrival,
                new RunState(CompiledBehaviour.compile(params, params.tickMinutes()), customers, clock.ticks()),
                TickPlanner.customerStreams(behaviourRoot, n),
                new RunFingerprint(row.paramsSha256(), row.seed(), n, row.durationSimSeconds(),
                        row.tickSimSeconds()));
        session.cbEnabled = policy.centralBankFacility().enabled();
        Integer toggleAt = policy.centralBankFacility().toggleAtHour();
        if (toggleAt != null) {
            session.schedule((long) toggleAt * HOUR, ScheduledEvent.Type.CB_TOGGLE);
        }
        Integer closeAt = policy.withdrawalGate().closeAtHour();
        if (closeAt != null) {
            session.schedule((long) closeAt * HOUR, ScheduledEvent.Type.GATE_CLOSE);
        }
        snapshot(session, 0L);
        return session;
    }

    private static long share(long total, BigDecimal ratio) {
        return BigDecimal.valueOf(total).multiply(ratio).setScale(0, RoundingMode.FLOOR).longValueExact();
    }

    private void tick(Session s, int t) {
        long start = (long) t * s.clock.tickSeconds();
        long end = s.clock.endOfTick(t);

        List<ScheduledEvent> due = new ArrayList<>();
        while (!s.events.isEmpty() && s.events.peek().simTime() <= start) {
            ScheduledEvent event = s.events.poll();
            due.add(event);
            s.apply(event);
        }
        boolean cbDue = due.stream().anyMatch(e -> e.type() == ScheduledEvent.Type.CB_TOGGLE);
        boolean gateDue = due.stream().anyMatch(e -> e.type() != ScheduledEvent.Type.CB_TOGGLE);

        TickDecisions decisions = TickPlanner.plan(s.state, t, new TickPlanner.PolicyState(s.gateClosed),
                s.customerStreams, s.arrival);
        if (due.isEmpty() && decisions.isEmpty() && !s.clock.isHourBoundary(end)) {
            s.fingerprint.tick(t, decisions.deciders(), 0, 0L, 0, s.state.queueLen());
            return;
        }
        // levers commit first: they lock bank_treasury, which every withdrawal path locks after the balances
        if (cbDue || gateDue) {
            tx.executeWithoutResult(status -> {
                if (cbDue) {
                    treasury.setCentralBankFacility(s.bank.bankId(), s.cbEnabled);
                }
                if (gateDue) {
                    treasury.setWithdrawalGate(s.bank.bankId(), s.gateClosed);
                }
            });
        }
        tx.executeWithoutResult(status -> {
            int settledCount = 0;
            long settledMinor = 0L;
            if (!decisions.isEmpty()) {
                BatchWithdrawalResult result = settle(s, t, end, decisions);
                // applied before the commit so the snapshot sees this tick; a rollback ends the run anyway
                s.state.apply(t, decisions, result.outcomes(), result.balancesAfter());
                settledCount = result.settledCount();
                settledMinor = result.settledMinor();
                s.failed = result.bankFailed();
            }
            s.fingerprint.tick(t, decisions.deciders(), settledCount, settledMinor,
                    decisions.size() - settledCount, s.state.queueLen());
            if (s.failed) {
                s.failedAt = end;
            }
            if (s.failed || s.clock.isHourBoundary(end)) {
                snapshot(s, end);
            }
        });
    }

    private BatchWithdrawalResult settle(Session s, int t, long simTime, TickDecisions decisions) {
        long[] all = s.bank.depositAccountIds();
        long[] accountIds = new long[decisions.size()];
        for (int k = 0; k < accountIds.length; k++) {
            accountIds[k] = all[decisions.customerIdx()[k]];
        }
        return ledger.settleWithdrawals(new WithdrawalBatch(s.bank.bankId(),
                Currency.getInstance(s.bank.currency()), accountIds, decisions.amount(),
                "sim:" + s.row.id() + ":t" + t + ":", "sim", s.row.id(), simTime));
    }

    /** Must run inside a transaction: reads the bank, publishes the snapshot, then checks the LCR gate rule. */
    private void snapshot(Session s, long simTime) {
        LiquidityReport r = treasury.liquidity(s.bank.bankId());
        long settledTotal = s.state.settledTotalMinor();
        RunSnapshotTaken snapshot = new RunSnapshotTaken(s.row.id(), simTime, r.status().name(), r.currency(),
                r.customerDepositsMinor(), r.insuredDepositsMinor(), r.uninsuredDepositsMinor(), r.cashMinor(),
                r.hqlaL1Minor(), r.hqlaL2aMinor(), r.loansMinor(), r.cbBorrowingMinor(), r.realizedLossesMinor(),
                r.equityMinor(), r.hqlaAfterHaircutMinor(), r.lcr() == null ? null : r.lcr().toPlainString(),
                r.lcrCompliant(), r.survivalHorizonHours(), s.state.outflowShare().toPlainString(),
                s.state.panicShare().toPlainString(), settledTotal - s.lastSnapshotSettled,
                s.state.settledCount(), s.state.queueLen(), s.gateClosed, r.centralBankFacilityEnabled());
        s.lastSnapshotSettled = settledTotal;
        if (simTime == 0L) {
            s.initial = new RunSummary(r.uninsuredDepositsMinor(), r.customerDepositsMinor());
        }
        s.fingerprint.snapshot(snapshot);
        s.snapshotCount++;
        events.publishEvent(snapshot);
        runs.progress(s.row.id(), simTime, s.snapshotCount);

        if (r.status() == BankStatus.FAILED) {
            s.failureReason = r.failureReason().name();
            // the bank can also be failed by a withdrawal from outside the run
            s.failed = true;
            if (s.failedAt == null) {
                s.failedAt = simTime;
            }
            return;
        }
        var gate = s.params.policy().withdrawalGate();
        if (!s.gateClosed && gate.closeWhenLcrBelow() != null && r.lcr() != null
                && r.lcr().compareTo(gate.closeWhenLcrBelow()) < 0) {
            s.closeGate(simTime);
            treasury.setWithdrawalGate(s.bank.bankId(), true);
        }
    }

    private void finish(Session s) {
        long[] balances = ledger.balancesOf(s.bank.depositAccountIds());
        for (int i = 0; i < balances.length; i++) {
            s.fingerprint.customer(i, balances[i]);
        }
        String outcome = s.failed ? "FAILED" : "SURVIVED";
        s.fingerprint.outcome(outcome, s.failureReason, s.failedAt);
        runs.complete(s.row.id(), outcome, s.failureReason, s.failedAt, s.fingerprint.sha256());
    }

    /** In-memory state of one execution; confined to the executing thread. */
    private static final class Session {

        final SimRunRow row;
        final ScenarioParams params;
        final VirtualClock clock;
        final CreatedBulkBank bank;
        final SplittableRandom arrival;
        final RunState state;
        final SplittableRandom[] customerStreams;
        final RunFingerprint fingerprint;
        final PriorityQueue<ScheduledEvent> events = new PriorityQueue<>();
        private long nextSeq;
        boolean gateClosed;
        boolean cbEnabled;
        boolean failed;
        Long failedAt;
        String failureReason;
        long lastSnapshotSettled;
        int snapshotCount;
        RunSummary initial;

        Session(SimRunRow row, ScenarioParams params, VirtualClock clock, CreatedBulkBank bank,
                SplittableRandom arrival, RunState state, SplittableRandom[] customerStreams,
                RunFingerprint fingerprint) {
            this.row = row;
            this.params = params;
            this.clock = clock;
            this.bank = bank;
            this.arrival = arrival;
            this.state = state;
            this.customerStreams = customerStreams;
            this.fingerprint = fingerprint;
        }

        void schedule(long simTime, ScheduledEvent.Type type) {
            events.add(new ScheduledEvent(simTime, nextSeq++, type));
        }

        void apply(ScheduledEvent event) {
            switch (event.type()) {
                case CB_TOGGLE -> cbEnabled = !cbEnabled;
                case GATE_CLOSE -> closeGate(event.simTime());
                case GATE_OPEN -> gateClosed = false;
            }
        }

        void closeGate(long simTime) {
            gateClosed = true;
            Integer reopenAfter = params.policy().withdrawalGate().reopenAfterHours();
            if (reopenAfter != null) {
                schedule(simTime + (long) reopenAfter * HOUR, ScheduledEvent.Type.GATE_OPEN);
            }
        }
    }
}
