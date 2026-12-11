package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import com.bankrun.simulation.internal.scenario.ScenarioParams.CentralBankFacility;
import com.bankrun.simulation.internal.scenario.ScenarioParams.Policy;
import com.bankrun.treasury.TreasuryService;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

/** Regressions found by the M3 review. */
@SpringBootTest
@Import({TestcontainersConfiguration.class, ReviewFixesTests.FailBankAtHourOne.class})
class ReviewFixesTests {

	/** Stands in for an outside withdrawal that fails the run's bank between two snapshots. */
	@TestConfiguration
	static class FailBankAtHourOne {

		static volatile long failRunId = -1;

		@Bean
		Object failer(JdbcTemplate jdbc) {
			return new Object() {
				@EventListener
				void on(RunSnapshotTaken s) {
					if (s.runId() == failRunId && s.simTime() == 3600) {
						jdbc.update("UPDATE bank_treasury SET status = 'FAILED', failure_reason = 'ILLIQUID', "
								+ "failed_at = now() WHERE bank_id = (SELECT bank_id FROM sim_run WHERE id = ?)", s.runId());
					}
				}
			};
		}
	}

	@Autowired
	private RunEngine engine;
	@Autowired
	private ScenarioRepository scenarios;
	@Autowired
	private SimRunRepository runRows;
	@Autowired
	private SimulationRuns runs;
	@Autowired
	private JdbcTemplate jdbc;
	@MockitoSpyBean
	private TreasuryService treasury;
	@MockitoSpyBean
	private BatchLedgerService ledger;

	@Test
	void leversAreNotAppliedInTheTransactionThatLocksBalances() {
		Set<Long> leverTx = new HashSet<>();
		Set<Long> settleTx = new HashSet<>();
		doAnswer(i -> record(i, leverTx)).when(AopTestUtils.<TreasuryService>getUltimateTargetObject(treasury)).setCentralBankFacility(anyLong(), anyBoolean());
		doAnswer(i -> record(i, settleTx)).when(AopTestUtils.<BatchLedgerService>getUltimateTargetObject(ledger)).settleWithdrawals(any());

		long id = SimulationFixtures.queue(scenarios, runRows, "SVB_LIKE", 1L, 20_000, 6,
				p -> new Policy(p.depositInsuranceCapMinor(),
						new CentralBankFacility(false, p.centralBankFacility().penaltyRate(), 3),
						p.withdrawalLimitPerDayMinor(), p.withdrawalGate(), p.depositRateRaise()));
		engine.execute(id);

		assertThat(leverTx).isNotEmpty().doesNotContainAnyElementsOf(settleTx);
	}

	private Object record(InvocationOnMock invocation, Set<Long> into) throws Throwable {
		into.add(jdbc.queryForObject("SELECT txid_current()", Long.class));
		return invocation.callRealMethod();
	}

	@Test
	void aBankFailedBetweenWithdrawalsEndsTheRunAsFailed() {
		long id = SimulationFixtures.queue(scenarios, runRows, "CALM", 1L, 3, 4);
		FailBankAtHourOne.failRunId = id;

		engine.execute(id);

		RunView run = runs.find(id).orElseThrow();
		assertThat(run.status()).isEqualTo(RunStatus.COMPLETED);
		assertThat(run.outcome()).isEqualTo(RunOutcome.FAILED);
		assertThat(run.failedAtSimTime()).isEqualTo(run.simTime());
	}

	@Test
	void aFailedStatisticsRefreshDoesNotFailTheRun() {
		doThrow(new IllegalStateException("analyze failed"))
				.when(AopTestUtils.<BatchLedgerService>getUltimateTargetObject(ledger)).refreshStatistics();
		long id = SimulationFixtures.queue(scenarios, runRows, "CALM", 1L, 3, 4);

		engine.execute(id);

		assertThat(runs.find(id).orElseThrow().status()).isEqualTo(RunStatus.COMPLETED);
	}
}
