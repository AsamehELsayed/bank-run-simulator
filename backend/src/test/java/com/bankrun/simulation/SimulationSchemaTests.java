package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** Proves the V9 constraints and triggers with plain SQL only. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SimulationSchemaTests {

	private static final String CHECK_VIOLATION = "23514";
	private static final String UNIQUE_VIOLATION = "23505";
	private static final String OBJECT_NOT_IN_STATE = "55000";
	private static final String SHA = "0".repeat(64);
	private static final String COMPLETE = "UPDATE sim_run SET status = 'COMPLETED', outcome = 'SURVIVED', "
			+ "result_sha256 = repeat('a', 64), finished_at = now() WHERE id = ?";
	private static final String ABORT = "UPDATE sim_run SET status = 'ABORTED', error_code = 'RESTART', "
			+ "finished_at = now() WHERE id = ?";
	private static final String ERROR = "UPDATE sim_run SET status = 'ERROR', error_code = 'ENGINE_ERROR', "
			+ "finished_at = now() WHERE id = ?";

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void scenarioChecks() {
		String insert = "INSERT INTO scenario (code, name, built_in, params, params_sha256) VALUES (?, ?, ?, '{}', ?)";

		assertState(CHECK_VIOLATION, () -> jdbc.update(insert, null, "n", true, SHA));
		assertState(CHECK_VIOLATION, () -> jdbc.update(insert, "CODE_X", "n", false, SHA));
		assertState(CHECK_VIOLATION, () -> jdbc.update(insert, "bad", "n", true, SHA));
		assertState(CHECK_VIOLATION, () -> jdbc.update(insert, null, "", false, SHA));
		String code = "C" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
		jdbc.update(insert, code, "n", true, SHA);
		assertState(UNIQUE_VIOLATION, () -> jdbc.update(insert, code, "n", true, SHA));
	}

	@Test
	void runLifecycleAndTerminalImmutability() {
		long run = newRun();
		jdbc.update("UPDATE sim_run SET status = 'RUNNING', started_at = now() WHERE id = ?", run);
		jdbc.update("UPDATE sim_run SET sim_time = 3600, snapshot_count = 2 WHERE id = ?", run);
		jdbc.update(COMPLETE, run);

		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update("UPDATE sim_run SET sim_time = 7200 WHERE id = ?", run));
		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update(ABORT, run));
		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update("DELETE FROM sim_run WHERE id = ?", run));

		for (String terminal : new String[] {ABORT, ERROR}) {
			long other = newRun();
			jdbc.update(terminal, other);
			assertState(OBJECT_NOT_IN_STATE,
					() -> jdbc.update("UPDATE sim_run SET status = 'RUNNING' WHERE id = ?", other));
		}
	}

	@Test
	void illegalTransitionsAreRejected() {
		long queued = newRun();
		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update(COMPLETE, queued));
		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update("DELETE FROM sim_run WHERE id = ?", queued));

		long running = newRun();
		jdbc.update("UPDATE sim_run SET status = 'RUNNING' WHERE id = ?", running);
		assertState(OBJECT_NOT_IN_STATE,
				() -> jdbc.update("UPDATE sim_run SET status = 'QUEUED' WHERE id = ?", running));
	}

	@Test
	void requestColumnsAreImmutable() {
		long run = newRun();
		long otherScenario = newScenario();

		for (String assignment : new String[] {"scenario_id = " + otherScenario, "idempotency_key = 'zzz'",
				"request_sha256 = repeat('b', 64)", "seed = 99", "customer_count = 2", "duration_sim_seconds = 7200",
				"tick_sim_seconds = 60", "params = '{\"a\":1}'", "params_sha256 = repeat('b', 64)"}) {
			assertState(OBJECT_NOT_IN_STATE,
					() -> jdbc.update("UPDATE sim_run SET " + assignment + " WHERE id = ?", run));
		}
	}

	@Test
	void bankIdChangesOnlyFromNull() {
		long run = newRun();
		long bank = newBank();
		long other = newBank();
		jdbc.update("UPDATE sim_run SET bank_id = ? WHERE id = ?", bank, run);

		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update("UPDATE sim_run SET bank_id = ? WHERE id = ?", other, run));
		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update("UPDATE sim_run SET bank_id = NULL WHERE id = ?", run));
	}

	@Test
	void runChecks() {
		long run = newRun();
		jdbc.update("UPDATE sim_run SET status = 'RUNNING' WHERE id = ?", run);

		assertState(CHECK_VIOLATION, () -> jdbc.update("UPDATE sim_run SET status = 'COMPLETED' WHERE id = ?", run));
		assertState(CHECK_VIOLATION, () -> jdbc.update("UPDATE sim_run SET status = 'ERROR' WHERE id = ?", run));
		assertState(CHECK_VIOLATION, () -> jdbc.update("UPDATE sim_run SET outcome = 'FAILED' WHERE id = ?", run));
		assertState(CHECK_VIOLATION,
				() -> jdbc.update("UPDATE sim_run SET failure_reason = 'ILLIQUID' WHERE id = ?", run));
		assertState(CHECK_VIOLATION, () -> jdbc.update("UPDATE sim_run SET snapshot_count = -1 WHERE id = ?", run));
	}

	@Test
	void customerOriginIsExactlyOneOfRunOrGeneration() {
		long run = newRun();
		long bank = newBank();
		long generation = newGeneration(bank);

		assertState(CHECK_VIOLATION, () -> newCustomer(bank, null, null, 0));
		assertState(CHECK_VIOLATION, () -> newCustomer(bank, run, generation, 0));
		newCustomer(bank, run, null, 0);
		newCustomer(bank, null, generation, 0);
		assertState(UNIQUE_VIOLATION, () -> newCustomer(bank, run, null, 0));
		assertState(UNIQUE_VIOLATION, () -> newCustomer(bank, null, generation, 0));
	}

	@Test
	void writeOnceTablesForbidUpdateAndDelete() {
		long scenario = newScenario();
		long bank = newBank();
		long generation = newGeneration(bank);
		long customer = newCustomer(bank, null, generation, 0);

		assertFrozen("scenario", "name = 'x'", scenario);
		assertFrozen("customer_generation", "seed = 5", generation);
		assertFrozen("sim_customer", "network_degree = 5", customer);
	}

	private void assertFrozen(String table, String assignment, long id) {
		assertState(OBJECT_NOT_IN_STATE,
				() -> jdbc.update("UPDATE " + table + " SET " + assignment + " WHERE id = ?", id));
		assertState(OBJECT_NOT_IN_STATE, () -> jdbc.update("DELETE FROM " + table + " WHERE id = ?", id));
	}

	private long newScenario() {
		return jdbc.queryForObject("INSERT INTO scenario (name, built_in, params, params_sha256) "
				+ "VALUES ('s', false, '{}', ?) RETURNING id", Long.class, SHA);
	}

	private long newRun() {
		return jdbc.queryForObject("INSERT INTO sim_run (scenario_id, idempotency_key, request_sha256, seed, "
				+ "customer_count, duration_sim_seconds, tick_sim_seconds, params, params_sha256) "
				+ "VALUES (?, ?, ?, 1, 1, 3600, 300, '{}', ?) RETURNING id", Long.class,
				newScenario(), UUID.randomUUID().toString(), SHA, SHA);
	}

	private long newBank() {
		return jdbc.queryForObject("INSERT INTO bank (name, currency) VALUES ('b', 'USD') RETURNING id", Long.class);
	}

	private long newGeneration(long bank) {
		return jdbc.queryForObject("INSERT INTO customer_generation (bank_id, idempotency_key, request_sha256, seed, "
				+ "customer_count, total_deposits_minor, currency, retail_count, sme_count, corporate_count) "
				+ "VALUES (?, ?, ?, 1, 1, 100, 'USD', 1, 0, 0) RETURNING id", Long.class,
				bank, UUID.randomUUID().toString(), SHA);
	}

	private long newCustomer(long bank, Long run, Long generation, int ordinal) {
		long account = jdbc.queryForObject("INSERT INTO account (bank_id, type, currency) "
				+ "VALUES (?, 'CUSTOMER_DEPOSIT', 'USD') RETURNING id", Long.class, bank);
		return jdbc.queryForObject("INSERT INTO sim_customer (bank_id, account_id, sim_run_id, generation_id, "
				+ "ordinal, segment, opening_balance_minor, network_degree) "
				+ "VALUES (?, ?, ?, ?, ?, 'RETAIL', 100, 1) RETURNING id", Long.class,
				bank, account, run, generation, ordinal);
	}

	private static void assertState(String sqlState, Runnable statement) {
		assertThatThrownBy(statement::run).satisfies(e -> assertThat(sqlState(e)).isEqualTo(sqlState));
	}

	private static String sqlState(Throwable t) {
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c instanceof SQLException sql) {
				return sql.getSQLState();
			}
		}
		throw new AssertionError("no SQLException in cause chain of " + t, t);
	}
}
