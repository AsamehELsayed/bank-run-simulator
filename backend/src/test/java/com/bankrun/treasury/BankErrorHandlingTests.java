package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.bankrun.TestcontainersConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Review findings 2 and 3: every error of {@code /api/banks} is an RFC 9457 problem (CLAUDE.md section 9). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class BankErrorHandlingTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	@LocalServerPort
	int port;

	@MockitoBean
	TreasuryService treasury;

	private HttpResponse<String> post(String body) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/banks"))
				.timeout(Duration.ofSeconds(10))
				.header("Content-Type", "application/json")
				.header("Idempotency-Key", TreasuryFixtures.uniqueKey())
				.POST(HttpRequest.BodyPublishers.ofString(body))
				.build();
		return client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static final String VALID = "{\"name\":\"B\",\"currency\":\"EGP\","
			+ "\"assets\":{\"cashMinor\":1,\"hqlaL1Minor\":0,\"hqlaL2aMinor\":0,\"loansMinor\":0},\"deposits\":[]}";

	@Test
	void nullDepositElementIsA400Problem() throws Exception {
		HttpResponse<String> r = post("{\"name\":\"B\",\"currency\":\"EGP\","
				+ "\"assets\":{\"cashMinor\":1,\"hqlaL1Minor\":0,\"hqlaL2aMinor\":0,\"loansMinor\":0},\"deposits\":[null]}");
		assertThat(r.statusCode()).isEqualTo(400);
		assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
	}

	@Test
	void unexpectedExceptionIsAGeneric500Problem() throws Exception {
		when(treasury.createBank(any())).thenThrow(new IllegalStateException("secret internal detail jdbc:postgresql"));
		HttpResponse<String> r = post(VALID);
		assertThat(r.statusCode()).isEqualTo(500);
		assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
		JsonNode body = JSON.readTree(r.body());
		assertThat(body.get("status").asInt()).isEqualTo(500);
		assertThat(r.body()).doesNotContain("secret internal detail").doesNotContain("jdbc");
	}
}
