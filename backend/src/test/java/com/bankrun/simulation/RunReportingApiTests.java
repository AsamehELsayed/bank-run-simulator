package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Snapshot persistence, the SSE stream and the report, over a real run. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class RunReportingApiTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newHttpClient();

	@LocalServerPort
	int port;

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

	private HttpResponse<String> get(String path, String lastEventId) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.timeout(Duration.ofSeconds(30));
		if (lastEventId != null) {
			request.header("Last-Event-ID", lastEventId);
		}
		return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static List<String> ids(String body) {
		return body.lines().filter(l -> l.startsWith("id:")).map(l -> l.substring(3).trim()).toList();
	}

	@Test
	void streamsOrderedSnapshotsThenServesTheReport() throws Exception {
		long runId = SimulationFixtures.run(engine, scenarios, runRows, "CALM", 3L, 1_000, 3);

		HttpResponse<String> stream = get("/api/runs/" + runId + "/stream", null);

		assertThat(stream.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
		assertThat(ids(stream.body())).containsExactly("0", "3600", "7200", "10800");
		assertThat(stream.body()).contains("event:end").contains("\"outcome\":\"SURVIVED\"");
		assertThat(ids(get("/api/runs/" + runId + "/stream", "3600").body())).containsExactly("7200", "10800");

		JsonNode report = JSON.readTree(get("/api/runs/" + runId + "/report", null).body());
		assertThat(report.get("resultSha256").textValue())
				.isEqualTo(runs.find(runId).orElseThrow().resultSha256());
		assertThat(report.get("initialDepositsMinor").longValue() - report.get("totalWithdrawnMinor").longValue())
				.isEqualTo(report.get("finalDepositsMinor").longValue());
		assertThat(report.get("snapshotCount").intValue()).isEqualTo(4);
		assertThat(report.get("outflowShareAt24h").isNull()).isTrue();

		assertThatThrownBy(() -> jdbc.update("DELETE FROM metric_snapshot WHERE sim_run_id = ?", runId))
				.hasMessageContaining("append-only");
	}

	@Test
	void unfinishedAndUnknownRunsAreProblems() throws Exception {
		long queued = SimulationFixtures.queue(scenarios, runRows, "CALM", 4L, 100, 3);

		HttpResponse<String> unfinished = get("/api/runs/" + queued + "/report", null);
		assertThat(unfinished.statusCode()).isEqualTo(409);
		assertThat(unfinished.body()).contains("urn:bankrun:problem:run-not-finished");
		assertThat(get("/api/runs/999999999/report", null).statusCode()).isEqualTo(404);
		assertThat(get("/api/runs/999999999/stream", null).statusCode()).isEqualTo(404);
		runRows.markError(queued);
	}
}
