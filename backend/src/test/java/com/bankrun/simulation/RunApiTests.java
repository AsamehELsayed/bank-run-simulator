package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class RunApiTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newHttpClient();
	private static final String SMALL = "{\"customers\": 1000, \"durationHours\": 3}";

	@LocalServerPort
	int port;

	@Autowired
	ScenarioRepository scenarios;

	private long calm() {
		return scenarios.list().stream().filter(r -> "CALM".equals(r.code())).findFirst().orElseThrow().id();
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

	@Test
	void startsARunReplaysItAndRejectsReuse() throws Exception {
		String path = "/api/scenarios/" + calm() + "/runs";
		String key = UUID.randomUUID().toString();

		HttpResponse<String> first = send(path, key, SMALL);
		HttpResponse<String> replay = send(path, key, SMALL);
		HttpResponse<String> reused = send(path, key, "{\"customers\": 1001, \"durationHours\": 3}");

		assertThat(first.statusCode()).isEqualTo(202);
		assertThat(replay.statusCode()).isEqualTo(200);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(replay.body()).isEqualTo(first.body());
		assertThat(reused.statusCode()).isEqualTo(422);

		String statusUrl = first.headers().firstValue("Location").orElseThrow();
		long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
		JsonNode status;
		do {
			Thread.sleep(200);
			status = JSON.readTree(send(statusUrl, null, null).body());
		} while (!"COMPLETED".equals(status.get("status").textValue()) && System.nanoTime() < deadline);
		assertThat(status.get("status").textValue()).isEqualTo("COMPLETED");
		assertThat(status.get("outcome").textValue()).isEqualTo("SURVIVED");
	}

	@Test
	void badRequestsAreProblems() throws Exception {
		String path = "/api/scenarios/" + calm() + "/runs";

		assertThat(send(path, null, SMALL).statusCode()).isEqualTo(400);
		assertThat(send(path, UUID.randomUUID().toString(), "{\"policy\": {}}").statusCode()).isEqualTo(400);
		assertThat(send("/api/scenarios/999999999/runs", UUID.randomUUID().toString(), SMALL).statusCode())
				.isEqualTo(404);
		assertThat(send("/api/runs/999999999", null, null).statusCode()).isEqualTo(404);
	}
}
