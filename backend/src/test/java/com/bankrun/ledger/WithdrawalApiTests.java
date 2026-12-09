package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** HTTP contract of {@code POST /api/accounts/{id}/withdrawals} against a real PostgreSQL. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class WithdrawalApiTests {

	private static final String PROBLEM_JSON = "application/problem+json";
	private static final JsonMapper JSON = JsonMapper.builder().build();

	@LocalServerPort
	int port;

	@Autowired
	AccountService accounts;

	@Autowired
	LedgerService ledger;

	@Autowired
	DataSource dataSource;

	private static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	private LedgerFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new LedgerFixtures(accounts);
	}

	private HttpResponse<String> withdraw(long accountId, String key, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(
						URI.create("http://localhost:" + port + "/api/accounts/" + accountId + "/withdrawals"))
				.timeout(Duration.ofSeconds(10))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body));
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static String body(long amountMinor, String currency) {
		return "{\"amountMinor\": " + amountMinor + ", \"currency\": \"" + currency + "\"}";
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

	private static String ledgerType(String slug) {
		return "urn:bankrun:problem:" + slug;
	}

	@Test
	void settledWithdrawalReturns201WithBody() throws Exception {
		LedgerFixtures f = fixtures;
		BankAccounts bank = f.newBank(1_000_000L, "EGP");
		long customer = f.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(), body(2_500L, "EGP"));

		assertThat(response.statusCode()).isEqualTo(201);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		JsonNode node = json(response);
		assertThat(node.get("withdrawalId").isIntegralNumber()).isTrue();
		assertThat(node.get("accountId").longValue()).isEqualTo(customer);
		assertThat(node.get("amountMinor").longValue()).isEqualTo(2_500L);
		assertThat(node.get("currency").textValue()).isEqualTo("EGP");
		assertThat(node.get("status").textValue()).isEqualTo("SETTLED");
		assertThat(node.get("journalEntryId").isIntegralNumber()).isTrue();
		assertThat(node.get("balanceAfterMinor").longValue()).isEqualTo(47_500L);
		assertThat(node.get("requestedAt").isString()).isTrue();
		assertThat(node.get("settledAt").isString()).isTrue();
	}

	@Test
	void replayOfSettledKeyReturns200WithIdenticalBody() throws Exception {
		LedgerFixtures f = fixtures;
		BankAccounts bank = f.newBank(1_000_000L, "EGP");
		long customer = f.newFundedCustomer(bank, 50_000L);
		String key = uniqueKey();

		HttpResponse<String> original = withdraw(customer, key, body(2_500L, "EGP"));
		HttpResponse<String> replay = withdraw(customer, key, body(2_500L, "EGP"));

		assertThat(original.statusCode()).isEqualTo(201);
		assertThat(replay.statusCode()).isEqualTo(200);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(replay.body()).isEqualTo(original.body());
	}

	@Test
	void rejectedWithdrawalReturns409ProblemAndIdenticalReplay() throws Exception {
		LedgerFixtures f = fixtures;
		BankAccounts bank = f.newBank(1_000_000L, "EGP");
		long customer = f.newFundedCustomer(bank, 1_000L);
		String key = uniqueKey();

		HttpResponse<String> original = withdraw(customer, key, body(5_000L, "EGP"));
		HttpResponse<String> replay = withdraw(customer, key, body(5_000L, "EGP"));

		assertProblem(original, 409, ledgerType("insufficient-funds"));
		assertThat(original.headers().firstValue("Idempotent-Replayed")).isEmpty();
		JsonNode node = json(original);
		assertThat(node.get("withdrawalId").isIntegralNumber()).isTrue();
		assertThat(node.get("accountId").longValue()).isEqualTo(customer);
		// RFC 9457 "status" is the HTTP code; an extension "status" would duplicate the key, so it is not emitted
		assertThat(node.get("status").intValue()).isEqualTo(409);
		assertThat(original.body().split("\"status\"", -1)).hasSize(2);
		assertThat(node.get("withdrawalStatus").textValue()).isEqualTo("REJECTED");
		assertThat(node.get("rejectReason").textValue()).isEqualTo("INSUFFICIENT_FUNDS");
		assertThat(node.get("requestedAt").isString()).isTrue();

		assertProblem(replay, 409, ledgerType("insufficient-funds"));
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).contains("true");
		assertThat(replay.body()).isEqualTo(original.body());
	}

	@Test
	void missingIdempotencyKeyReturns400ProblemDetail() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, null, body(2_500L, "EGP"));

		assertProblem(response, 400, "about:blank");
	}

	@Test
	void blankIdempotencyKeyReturns400() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, "   ", body(2_500L, "EGP"));

		assertProblem(response, 400, ledgerType("invalid-idempotency-key"));
	}

	@Test
	void tooLongIdempotencyKeyReturns400() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, "k".repeat(256), body(2_500L, "EGP"));

		assertProblem(response, 400, ledgerType("invalid-idempotency-key"));
	}

	@Test
	void fractionalAmountReturns400() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(),
				"{\"amountMinor\": 12.5, \"currency\": \"EGP\"}");

		assertProblem(response, 400, "about:blank");
	}

	@Test
	void stringAmountReturns400() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(),
				"{\"amountMinor\": \"2500\", \"currency\": \"EGP\"}");

		assertProblem(response, 400, "about:blank");
		assertThat(ledger.balanceOf(customer).balance().amountMinor()).isEqualTo(50_000L);
	}

	@Test
	void zeroAmountReturns400() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(), body(0L, "EGP"));

		assertProblem(response, 400, "about:blank");
	}

	@Test
	void lowercaseCurrencyReturns400() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(), body(2_500L, "eur"));

		assertProblem(response, 400, "about:blank");
	}

	@Test
	void unknownIsoCurrencyReturns400InvalidRequest() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(), body(2_500L, "XXQ"));

		assertProblem(response, 400, ledgerType("invalid-request"));
	}

	@Test
	void malformedJsonReturns400() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(), "{\"amountMinor\": ");

		assertProblem(response, 400, "about:blank");
	}

	@Test
	void unknownAccountReturns404() throws Exception {
		HttpResponse<String> response = withdraw(Long.MAX_VALUE - 1, uniqueKey(), body(2_500L, "EGP"));

		assertProblem(response, 404, ledgerType("account-not-found"));
	}

	@Test
	void currencyMismatchReturns422() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);

		HttpResponse<String> response = withdraw(customer, uniqueKey(), body(2_500L, "USD"));

		assertProblem(response, 422, ledgerType("currency-mismatch"));
	}

	@Test
	void nonDepositAccountReturns422() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");

		HttpResponse<String> response = withdraw(bank.cashReserveAccountId(), uniqueKey(), body(2_500L, "EGP"));

		assertProblem(response, 422, ledgerType("account-not-withdrawable"));
	}

	@Test
	void reusedKeyWithDifferentAmountReturns422() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);
		String key = uniqueKey();

		HttpResponse<String> original = withdraw(customer, key, body(2_500L, "EGP"));
		HttpResponse<String> reused = withdraw(customer, key, body(3_000L, "EGP"));

		assertThat(original.statusCode()).isEqualTo(201);
		assertProblem(reused, 422, ledgerType("idempotency-key-reused"));
	}

	@Test
	void reserveShortfallReturns503InsufficientLiquidityAndKeyIsRetryable() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 500L); // reserve 1500, customer 500
		// move 1400 of the reserve to equity: reserve 100 < 300 <= customer 500
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, "drain:" + uniqueKey(), "tester",
				new NewPosting(bank.cashReserveAccountId(), Money.of(-1_400L, "EGP")),
				new NewPosting(bank.equityAccountId(), Money.of(1_400L, "EGP"))));
		String key = uniqueKey();

		HttpResponse<String> response = withdraw(customer, key, body(300L, "EGP"));

		assertProblem(response, 503, ledgerType("insufficient-liquidity"));
		assertThat(response.headers().firstValue("Retry-After")).isEmpty();
		assertThat(ledger.balanceOf(customer).balance().amountMinor()).isEqualTo(500L);

		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, "refill:" + uniqueKey(), "tester",
				new NewPosting(bank.cashReserveAccountId(), Money.of(1_400L, "EGP")),
				new NewPosting(bank.equityAccountId(), Money.of(-1_400L, "EGP"))));
		HttpResponse<String> retry = withdraw(customer, key, body(300L, "EGP"));
		assertThat(retry.statusCode()).isEqualTo(201);
	}

	@Test
	void lockTimeoutReturns503LedgerBusyWithRetryAfterAndKeyIsRetryable() throws Exception {
		BankAccounts bank = fixtures.newBank(1_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50_000L);
		String key = uniqueKey();

		HttpResponse<String> busy;
		try (Connection holder = dataSource.getConnection()) {
			holder.setAutoCommit(false);
			try (PreparedStatement lock = holder.prepareStatement(
					"SELECT balance_minor FROM account_balance WHERE account_id = ? FOR UPDATE")) {
				lock.setLong(1, customer);
				lock.executeQuery().close();
				// the request waits for lock_timeout (5s) on the customer row, then fails while we still hold it
				busy = withdraw(customer, key, body(2_500L, "EGP"));
			}
			finally {
				holder.rollback();
			}
		}

		assertProblem(busy, 503, ledgerType("ledger-busy"));
		assertThat(busy.headers().firstValue("Retry-After")).contains("1");
		assertThat(ledger.balanceOf(customer).balance().amountMinor()).isEqualTo(50_000L);

		HttpResponse<String> retry = withdraw(customer, key, body(2_500L, "EGP"));
		assertThat(retry.statusCode()).isEqualTo(201);
		assertThat(json(retry).get("balanceAfterMinor").longValue()).isEqualTo(47_500L);
	}
}
