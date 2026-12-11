package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class ScenarioApiTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newHttpClient();

	@LocalServerPort
	int port;

	private HttpResponse<String> send(String path, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
		if (body != null) {
			request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
		}
		return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void createsACustomScenarioAndServesIt() throws Exception {
		String json = new ClassPathResource("scenarios/rumor.json").getContentAsString(StandardCharsets.UTF_8)
				.replace("\"Rumor\"", "\"My rumor\"");

		HttpResponse<String> created = send("/api/scenarios", json);

		assertThat(created.statusCode()).isEqualTo(201);
		JsonNode node = JSON.readTree(created.body());
		assertThat(node.get("builtIn").booleanValue()).isFalse();
		assertThat(node.get("name").textValue()).isEqualTo("My rumor");
		HttpResponse<String> read = send(created.headers().firstValue("Location").orElseThrow(), null);
		assertThat(read.body()).isEqualTo(created.body());

		JsonNode list = JSON.readTree(send("/api/scenarios", null).body());
		assertThat(list.get(0).get("code").textValue()).isEqualTo("CALM");
		assertThat(list.get(list.size() - 1).get("builtIn").booleanValue()).isFalse();
	}

	@Test
	void invalidAndUnknownScenariosAreProblems() throws Exception {
		HttpResponse<String> invalid = send("/api/scenarios", "{\"schemaVersion\": 1}");
		assertThat(invalid.statusCode()).isEqualTo(400);
		assertThat(invalid.body()).contains("urn:bankrun:problem:invalid-scenario");

		HttpResponse<String> unknown = send("/api/scenarios/999999999", null);
		assertThat(unknown.statusCode()).isEqualTo(404);
		assertThat(unknown.body()).contains("urn:bankrun:problem:scenario-not-found");
	}
}
