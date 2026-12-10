package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** HTTP contract of {@code /api/banks} against a real PostgreSQL. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class BankApiTests {

	private static final String PROBLEM_JSON = "application/problem+json";
	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	/** Scenario A / Ex1 deposits: 500, 4500, 10000. */
	private static final String DEPOSITS_A = "[{\"balanceMinor\":500},{\"balanceMinor\":4500},{\"balanceMinor\":10000}]";

	@LocalServerPort
	int port;

	private HttpResponse<String> post(String key, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/banks"))
				.timeout(Duration.ofSeconds(10))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body));
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> withdraw(long accountId, long amountMinor) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(
						URI.create("http://localhost:" + port + "/api/accounts/" + accountId + "/withdrawals"))
				.timeout(Duration.ofSeconds(10))
				.header("Content-Type", "application/json")
				.header("Idempotency-Key", uniqueKey())
				.POST(HttpRequest.BodyPublishers.ofString(
						"{\"amountMinor\": " + amountMinor + ", \"currency\": \"EGP\"}"))
				.build();
		return client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> liquidity(String bankId) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/banks/" + bankId + "/liquidity"))
				.timeout(Duration.ofSeconds(10))
				.GET()
				.build();
		return client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	/** Bank body with the Scenario A assets (cash given, L1 2000, L2A 4000, loans 10000), cap 1000, CB on. */
	private static String bankBody(long cashMinor, String deposits, String rateJson) {
		return "{\"name\":\"Demo Bank\",\"currency\":\"EGP\","
				+ "\"assets\":{\"cashMinor\":" + cashMinor + ",\"hqlaL1Minor\":2000,\"hqlaL2aMinor\":4000,\"loansMinor\":10000},"
				+ "\"deposits\":" + deposits + ","
				+ "\"depositInsuranceCapMinor\":1000,\"centralBankFacilityEnabled\":true,\"cbPenaltyRate\":" + rateJson + "}";
	}

	private static String scenarioABody() {
		return bankBody(1000L, DEPOSITS_A, "\"0.010000\"");
	}

	private static String uniqueKey() {
		return UUID.randomUUID().toString();
	}

	private static JsonNode json(HttpResponse<String> response) {
		return JSON.readTree(response.body());
	}

	private static void assertProblem(HttpResponse<String> response, int status, String type) {
		assertThat(response.statusCode()).isEqualTo(status);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith(PROBLEM_JSON);
		// RFC 9457: Spring omits "type" when it is the about:blank default
		JsonNode typeNode = json(response).get("type");
		assertThat(typeNode == null ? "about:blank" : typeNode.textValue()).isEqualTo(type);
	}

	private static String problemType(String slug) {
		return "urn:bankrun:problem:" + slug;
	}

	@Test
	void createReturns201WithBody() throws Exception {
		HttpResponse<String> response = post(uniqueKey(), scenarioABody());

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		JsonNode node = json(response);
		assertThat(node.get("bankId").isIntegralNumber()).isTrue();
		assertThat(node.get("name").textValue()).isEqualTo("Demo Bank");
		assertThat(node.get("currency").textValue()).isEqualTo("EGP");
		assertThat(node.get("initialEquityMinor").longValue()).isEqualTo(2_000L);
		JsonNode accounts = node.get("accounts");
		for (String field : new String[] {"cashReserve", "equity", "hqlaL1", "hqlaL2a", "loans", "cbBorrowing",
				"fireSaleLoss", "cbPenaltyExpense"}) {
			assertThat(accounts.get(field).isIntegralNumber()).as(field).isTrue();
		}
		assertThat(node.get("depositAccountIds")).hasSize(3);
		assertThat(node.get("depositAccountIds").get(2).isIntegralNumber()).isTrue();
	}

	@Test
	void replayReturns200WithIdenticalBody() throws Exception {
		String key = uniqueKey();

		HttpResponse<String> original = post(key, scenarioABody());
		HttpResponse<String> replay = post(key, scenarioABody());

		assertThat(original.statusCode()).isEqualTo(201);
		assertThat(replay.statusCode()).isEqualTo(200);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(replay.body()).isEqualTo(original.body());
	}

	@Test
	void missingIdempotencyKeyReturns400Problem() throws Exception {
		HttpResponse<String> response = post(null, scenarioABody());

		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith(PROBLEM_JSON);
	}

	@Test
	void invalidIdempotencyKeyReturns400Problem() throws Exception {
		HttpResponse<String> response = post("bad key with spaces", scenarioABody());

		assertProblem(response, 400, problemType("invalid-idempotency-key"));
	}

	@Test
	void sameKeyDifferentPayloadReturns422() throws Exception {
		String key = uniqueKey();
		HttpResponse<String> original = post(key, scenarioABody());
		HttpResponse<String> other = post(key, bankBody(1001L, DEPOSITS_A, "\"0.010000\""));

		assertThat(original.statusCode()).isEqualTo(201);
		assertProblem(other, 422, problemType("idempotency-key-reused"));
	}

	@Test
	void malformedPayloadsReturn400() throws Exception {
		String manyDeposits = "[" + IntStream.range(0, 1001)
				.mapToObj(i -> "{\"balanceMinor\":1}").collect(Collectors.joining(",")) + "]";
		String[] bodies = {
				bankBody(12L, DEPOSITS_A, "\"0.010000\"").replace("\"cashMinor\":12", "\"cashMinor\":12.5"),
				bankBody(-1L, DEPOSITS_A, "\"0.010000\""),
				bankBody(1000L, DEPOSITS_A, "\"0.0100001\""),
				bankBody(1000L, "[{\"balanceMinor\":0},{\"balanceMinor\":4500}]", "\"0.010000\""),
				bankBody(1000L, manyDeposits, "\"0.010000\""),
				scenarioABody().replace("\"EGP\"", "\"eur\""),
				scenarioABody().replace("\"EGP\"", "\"ABC\""),
		};
		for (String body : bodies) {
			HttpResponse<String> response = post(uniqueKey(), body);
			assertThat(response.statusCode()).as(body).isEqualTo(400);
			assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith(PROBLEM_JSON);
		}
	}

	@Test
	void nonPositiveEquityReturns422() throws Exception {
		// assets 17000, deposits 17000: equity exactly 0
		String deposits = "[{\"balanceMinor\":17000}]";

		HttpResponse<String> response = post(uniqueKey(), bankBody(1000L, deposits, "\"0.010000\""));

		assertProblem(response, 422, problemType("invalid-balance-sheet"));
	}

	@Test
	void liquidityOfScenarioASetupReturnsExactFigures() throws Exception {
		long bankId = json(post(uniqueKey(), scenarioABody())).get("bankId").longValue();

		HttpResponse<String> response = liquidity(String.valueOf(bankId));

		assertThat(response.statusCode()).isEqualTo(200);
		JsonNode node = json(response);
		assertThat(node.get("bankId").longValue()).isEqualTo(bankId);
		assertThat(node.get("status").textValue()).isEqualTo("OPERATING");
		assertThat(node.get("failureReason").isNull()).isTrue();
		assertThat(node.get("cashMinor").longValue()).isEqualTo(1_000L);
		assertThat(node.get("customerDepositsMinor").longValue()).isEqualTo(15_000L);
		assertThat(node.get("insuredDepositsMinor").longValue()).isEqualTo(2_500L);
		assertThat(node.get("uninsuredDepositsMinor").longValue()).isEqualTo(12_500L);
		assertThat(node.get("equityMinor").longValue()).isEqualTo(2_000L);
		assertThat(node.get("hqlaAfterHaircutMinor").longValue()).isEqualTo(5_000L);
		assertThat(node.get("netOutflows30dMinor").longValue()).isEqualTo(3_250L);
		assertThat(node.get("lcr").isString()).isTrue();
		assertThat(node.get("lcr").textValue()).isEqualTo("1.538461");
		assertThat(node.get("lcrCompliant").booleanValue()).isTrue();
		assertThat(node.get("survivalHorizonHours").intValue()).isEqualTo(720);
		assertThat(node.get("survivalHorizonCapped").booleanValue()).isTrue();
		assertThat(node.get("centralBankFacilityEnabled").booleanValue()).isTrue();
		assertThat(node.get("cbPenaltyRate").textValue()).isEqualTo("0.010000");
		assertThat(node.get("depositInsuranceCapMinor").longValue()).isEqualTo(1_000L);
		assertThat(node.get("balanceSheetBalanced").booleanValue()).isTrue();
	}

	@Test
	void liquidityOfUnknownBankReturns404() throws Exception {
		HttpResponse<String> response = liquidity("999999999");

		assertProblem(response, 404, problemType("bank-not-found"));
	}

	@Test
	void scenarioAEndsWithBankFailedOverHttp() throws Exception {
		JsonNode bank = json(post(uniqueKey(), scenarioABody()));
		long bankId = bank.get("bankId").longValue();
		long deposit1 = bank.get("depositAccountIds").get(0).longValue();
		long deposit2 = bank.get("depositAccountIds").get(1).longValue();
		long deposit3 = bank.get("depositAccountIds").get(2).longValue();

		HttpResponse<String> w1 = withdraw(deposit3, 9_000L);
		HttpResponse<String> w2 = withdraw(deposit2, 4_500L);
		HttpResponse<String> w3 = withdraw(deposit3, 1_000L);
		HttpResponse<String> w4 = withdraw(deposit1, 100L);
		HttpResponse<String> liquidity = liquidity(String.valueOf(bankId));

		assertThat(w1.statusCode()).isEqualTo(201);
		assertThat(w2.statusCode()).isEqualTo(201);
		assertProblem(w3, 503, "urn:bankrun:problem:bank-failed");
		assertProblem(w4, 503, "urn:bankrun:problem:bank-failed");
		JsonNode node = json(liquidity);
		assertThat(node.get("status").textValue()).isEqualTo("FAILED");
		assertThat(node.get("failureReason").textValue()).isEqualTo("ILLIQUID");
		assertThat(node.get("survivalHorizonHours").intValue()).isZero();
		assertThat(node.get("balanceSheetBalanced").booleanValue()).isTrue();
	}
}
