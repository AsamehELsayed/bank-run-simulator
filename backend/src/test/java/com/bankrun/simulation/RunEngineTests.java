package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.ledger.LedgerService;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import com.bankrun.treasury.TreasuryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class RunEngineTests {

	@Autowired
	private RunEngine engine;
	@Autowired
	private ScenarioRepository scenarios;
	@Autowired
	private SimRunRepository runRows;
	@Autowired
	private SimulationRuns runs;
	@Autowired
	private LedgerService ledger;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private ApplicationEvents events;
	@MockitoSpyBean
	private TreasuryService treasury;

	private void assertLedgerIsSound(long bankId) {
		assertThat(ledger.reconcile(bankId).clean()).isTrue();
		assertThat(ledger.balanceSheet(bankId).balanced()).isTrue();
	}

	@Test
	void calmRunSurvivesWithHourlySnapshotsAndStampedEntries() {
		long runId = SimulationFixtures.run(engine, scenarios, runRows, "CALM", 1L, 2_000, 6);

		RunView run = runs.find(runId).orElseThrow();
		assertThat(run.status()).isEqualTo(RunStatus.COMPLETED);
		assertThat(run.outcome()).isEqualTo(RunOutcome.SURVIVED);
		assertThat(run.snapshotCount()).isEqualTo(7);
		assertThat(run.resultSha256()).hasSize(64);
		assertThat(events.stream(RunSnapshotTaken.class).filter(e -> e.runId() == runId)
				.map(RunSnapshotTaken::simTime)).containsExactly(0L, 3600L, 7200L, 10800L, 14400L, 18000L, 21600L);
		Long withdrawals = jdbc.queryForObject("SELECT count(*) FROM journal_entry WHERE bank_id = ? "
				+ "AND kind = 'WITHDRAWAL'", Long.class, run.bankId());
		Long stamped = jdbc.queryForObject("SELECT count(*) FROM journal_entry WHERE bank_id = ? "
				+ "AND kind = 'WITHDRAWAL' AND sim_run_id = ? AND sim_time % 300 = 0 AND sim_time > 0", Long.class,
				run.bankId(), runId);
		assertThat(withdrawals).isPositive().isEqualTo(stamped);
		assertLedgerIsSound(run.bankId());
	}

	@Test
	void svbLikeRunStopsWhenTheBankFails() {
		long runId = SimulationFixtures.run(engine, scenarios, runRows, "SVB_LIKE", 1L, 20_000, 48);

		RunView run = runs.find(runId).orElseThrow();
		assertThat(run.status()).isEqualTo(RunStatus.COMPLETED);
		assertThat(run.outcome()).isEqualTo(RunOutcome.FAILED);
		assertThat(run.failureReason()).isNotNull();
		assertThat(run.failedAtSimTime() % 300).isZero();
		assertThat(run.simTime()).isEqualTo(run.failedAtSimTime());
		assertLedgerIsSound(run.bankId());
	}

	@Test
	void anEngineFailureMarksTheRunErrorAndKeepsTheLedgerSound() {
		doCallRealMethod().doCallRealMethod().doThrow(new IllegalStateException("injected"))
				.when(treasury).liquidity(anyLong());

		long runId = SimulationFixtures.run(engine, scenarios, runRows, "CALM", 2L, 500, 6);

		RunView run = runs.find(runId).orElseThrow();
		assertThat(run.status()).isEqualTo(RunStatus.ERROR);
		assertThat(run.errorCode()).isEqualTo("ENGINE_ERROR");
		assertThat(run.snapshotCount()).isEqualTo(2);
		assertLedgerIsSound(run.bankId());
	}
}
