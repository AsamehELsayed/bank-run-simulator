package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class RunDeterminismTests {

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

	private RunView run(long seed) {
		long id = SimulationFixtures.run(engine, scenarios, runRows, "SVB_LIKE", seed, 5_000, 48);
		return runs.find(id).orElseThrow();
	}

	private List<Long> finalBalances(RunView run) {
		return jdbc.queryForList("SELECT b.balance_minor FROM sim_customer c JOIN account_balance b "
				+ "ON b.account_id = c.account_id WHERE c.sim_run_id = ? ORDER BY c.ordinal", Long.class, run.runId());
	}

	@Test
	void sameSeedGivesTheSameResultAndAnotherSeedDoesNot() {
		RunView first = run(7L);
		RunView second = run(7L);
		RunView other = run(8L);

		assertThat(first.status()).isEqualTo(RunStatus.COMPLETED);
		assertThat(second.resultSha256()).isEqualTo(first.resultSha256());
		assertThat(second.outcome()).isEqualTo(first.outcome());
		assertThat(second.failedAtSimTime()).isEqualTo(first.failedAtSimTime());
		assertThat(second.snapshotCount()).isEqualTo(first.snapshotCount());
		assertThat(finalBalances(second)).hasSize(5_000).isEqualTo(finalBalances(first));
		assertThat(other.resultSha256()).isNotEqualTo(first.resultSha256());
	}
}
