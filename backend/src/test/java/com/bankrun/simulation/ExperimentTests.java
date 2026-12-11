package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.RunRecovery;
import com.bankrun.simulation.internal.persistence.ExperimentRepository;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ExperimentTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newHttpClient();

	@LocalServerPort
	int port;

	@Autowired
	ScenarioRepository scenarios;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	ExperimentRepository experiments;

	@Autowired
	RunRecovery recovery;

	private String body(String extra) {
		long svb = scenarios.list().stream().filter(r -> "SVB_LIKE".equals(r.code())).findFirst().orElseThrow().id();
		return "{\"scenarioId\": " + svb + ", \"seeds\": 2, \"customers\": 500, \"durationHours\": 48, " + extra
				+ "}";
	}

	private HttpResponse<String> send(String path, String key, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
		if (body != null) {
			request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
		}
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	private JsonNode await(String url) throws Exception {
		long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
		JsonNode view;
		do {
			Thread.sleep(250);
			view = JSON.readTree(send(url, null, null).body());
		} while ("RUNNING".equals(view.get("status").textValue()) && System.nanoTime() < deadline);
		return view;
	}

	@Test
	void runsTheGridReplaysTheKeyAndIsDeterministic() throws Exception {
		String grid = body("\"insuranceCapsMinor\": [0, 100000000000], \"contagionPerHour\": [\"0\", \"0.5\"]");
		String key = UUID.randomUUID().toString();

		HttpResponse<String> first = send("/api/experiments", key, grid);
		assertThat(first.statusCode()).as(first.body()).isEqualTo(202);
		// only one experiment at a time
		assertThat(send("/api/experiments", UUID.randomUUID().toString(), grid).statusCode()).isEqualTo(503);

		String url = first.headers().firstValue("Location").orElseThrow();
		JsonNode view = await(url);

		assertThat(view.get("status").textValue()).isEqualTo("COMPLETED");
		assertThat(view.get("totalRuns").intValue()).isEqualTo(8);
		assertThat(view.get("completedRuns").intValue()).isEqualTo(8);
		assertThat(view.get("cells").size()).isEqualTo(4);
		for (JsonNode cell : view.get("cells")) {
			assertThat(cell.get("completed").intValue()).isEqualTo(2);
			// the headline figures agree with the outcomes of the cell's runs
			int survived = jdbc.sql("SELECT count(*) FROM experiment_run e JOIN sim_run r ON r.id = e.sim_run_id "
							+ "WHERE e.experiment_id = ? AND e.cap_minor = ? "
							+ "AND e.contagion_per_hour = CAST(? AS numeric) AND r.outcome = 'SURVIVED'")
					.params(view.get("id").longValue(), cell.get("capMinor").longValue(),
							cell.get("contagionPerHour").textValue())
					.query(Integer.class).single();
			assertThat(cell.get("survived").intValue()).isEqualTo(survived);
			assertThat(cell.get("survivalProbability").textValue())
					.isEqualTo(new String[] {"0.000000", "0.500000", "1.000000"}[survived]);
			// cap 0: every deposit is uninsured; the huge cap: none is
			assertThat(cell.get("uninsuredShare").textValue())
					.isEqualTo(cell.get("capMinor").longValue() == 0 ? "1.000000" : "0.000000");
		}
		HttpResponse<String> replay = send("/api/experiments", key, grid);
		assertThat(replay.statusCode()).isEqualTo(200);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(send("/api/experiments", key,
				body("\"insuranceCapsMinor\": [0], \"contagionPerHour\": [\"0\"]")).statusCode()).isEqualTo(422);

		JsonNode again = await(send("/api/experiments", UUID.randomUUID().toString(), grid).headers()
				.firstValue("Location").orElseThrow());
		assertThat(again.get("cells")).isEqualTo(view.get("cells"));
		// same seed and cell give the same fingerprint in both experiments
		assertThat(jdbc.sql("SELECT count(*) FROM (SELECT e.cap_minor, e.contagion_per_hour, e.seed "
				+ "FROM experiment_run e JOIN sim_run r ON r.id = e.sim_run_id "
				+ "GROUP BY 1, 2, 3 HAVING count(DISTINCT r.result_sha256) <> 1) d")
				.query(Integer.class).single()).isZero();
	}

	@Test
	void concurrentPostsWithOneKeyStartOneExperiment() throws Exception {
		String grid = body("\"insuranceCapsMinor\": [0], \"contagionPerHour\": [\"0\"]");
		String key = UUID.randomUUID().toString();
		int before = jdbc.sql("SELECT count(*) FROM experiment").query(Integer.class).single();

		List<HttpResponse<String>> responses = new ArrayList<>();
		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			for (Future<HttpResponse<String>> f : pool.invokeAll(
					Collections.<Callable<HttpResponse<String>>>nCopies(10, () -> send("/api/experiments", key, grid)))) {
				responses.add(f.get());
			}
		}

		assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(202, 200);
		assertThat(responses).filteredOn(r -> r.statusCode() == 202).hasSize(1);
		assertThat(jdbc.sql("SELECT count(*) FROM experiment").query(Integer.class).single()).isEqualTo(before + 1);
		assertThat(await(responses.get(0).headers().firstValue("Location").orElseThrow()).get("status").textValue())
				.isEqualTo("COMPLETED");
	}

	@Test
	void aRestartAbortsTheRunningExperiment() throws Exception {
		long scenario = scenarios.list().get(0).id();
		long id = experiments.insert(scenario, UUID.randomUUID().toString(), "0".repeat(64), "{}", 1);

		recovery.recover();

		assertThat(experiments.find(id).orElseThrow().status()).isEqualTo("ABORTED");
	}

	@Test
	void badRequestsAreProblems() throws Exception {
		String ok = "\"insuranceCapsMinor\": [0], \"contagionPerHour\": [\"0\"]";
		assertThat(send("/api/experiments", null, body(ok)).statusCode()).isEqualTo(400);
		for (String bad : new String[] {
				"\"insuranceCapsMinor\": [], \"contagionPerHour\": [\"0\"]",
				"\"insuranceCapsMinor\": [0, 0], \"contagionPerHour\": [\"0\"]",
				"\"insuranceCapsMinor\": [-1], \"contagionPerHour\": [\"0\"]",
				"\"insuranceCapsMinor\": [0], \"contagionPerHour\": [\"2\"]",
				"\"insuranceCapsMinor\": [0], \"contagionPerHour\": [\"0.1\", \"0.10\"]"}) {
			assertThat(send("/api/experiments", UUID.randomUUID().toString(), body(bad)).statusCode())
					.as(bad).isEqualTo(400);
		}
		assertThat(send("/api/experiments/999999999", null, null).statusCode()).isEqualTo(404);
	}
}
