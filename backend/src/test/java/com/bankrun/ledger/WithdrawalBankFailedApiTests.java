package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** HTTP 503 {@code bank-failed} contract, driven by a {@code @Primary} fake port imported only by this class. */
@Import({TestcontainersConfiguration.class, WithdrawalBankFailedApiTests.FailedBanksConfig.class})
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class WithdrawalBankFailedApiTests {

	static final Set<Long> FAILED = ConcurrentHashMap.newKeySet();

	@TestConfiguration(proxyBeanMethods = false)
	static class FailedBanksConfig {
		@Bean
		@Primary
		LiquidityPort failedBanksPort() {
			return new LiquidityPort() {
				@Override
				public Set<Long> withdrawalLockSet(long bankId) {
					return Set.of();
				}

				@Override
				public boolean isFailed(long bankId) {
					return FAILED.contains(bankId);
				}

				@Override
				public LiquidityResult raiseCash(long bankId, Money shortfall, String prefix, String createdBy) {
					return LiquidityResult.UNSUPPORTED;
				}
			};
		}
	}

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

	@LocalServerPort
	int port;

	@Autowired
	AccountService accounts;

	private LedgerFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new LedgerFixtures(accounts);
	}

	private HttpResponse<String> withdraw(long accountId, String key, long amount) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(
						URI.create("http://localhost:" + port + "/api/accounts/" + accountId + "/withdrawals"))
				.timeout(Duration.ofSeconds(10))
				.header("Content-Type", "application/json")
				.header("Idempotency-Key", key)
				.POST(HttpRequest.BodyPublishers.ofString(
						"{\"amountMinor\": " + amount + ", \"currency\": \"EGP\"}"))
				.build();
		return client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void failedBankAnswers503BankFailedProblemWithoutRetryAfter() throws Exception {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		FAILED.add(bank.bankId());

		HttpResponse<String> response = withdraw(customer, UUID.randomUUID().toString(), 100);

		assertThat(response.statusCode()).isEqualTo(503);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/problem+json");
		assertThat(response.headers().firstValue("Retry-After")).isEmpty();
		assertThat(response.headers().firstValue("Idempotent-Replayed")).isEmpty();
		JsonNode node = JSON.readTree(response.body());
		assertThat(node.get("type").textValue()).isEqualTo("urn:bankrun:problem:bank-failed");
		assertThat(node.get("status").intValue()).isEqualTo(503);
		assertThat(node.get("withdrawalStatus").textValue()).isEqualTo("REJECTED");
		assertThat(node.get("rejectReason").textValue()).isEqualTo("BANK_FAILED");
		assertThat(node.get("accountId").longValue()).isEqualTo(customer);
		assertThat(node.get("withdrawalId").isIntegralNumber()).isTrue();
		assertThat(node.get("requestedAt").isString()).isTrue();
	}

	@Test
	void replayReturnsSame503WithReplayedHeader() throws Exception {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		FAILED.add(bank.bankId());
		String key = UUID.randomUUID().toString();

		HttpResponse<String> first = withdraw(customer, key, 100);
		HttpResponse<String> replay = withdraw(customer, key, 100);

		assertThat(replay.statusCode()).isEqualTo(503);
		assertThat(replay.headers().firstValue("Idempotent-Replayed")).hasValue("true");
		assertThat(replay.headers().firstValue("Retry-After")).isEmpty();
		assertThat(replay.body()).isEqualTo(first.body());
	}

	@Test
	void healthyBankStillAnswers409ForInsufficientFunds() throws Exception {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 50);

		HttpResponse<String> response = withdraw(customer, UUID.randomUUID().toString(), 100);

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(JSON.readTree(response.body()).get("type").textValue())
				.isEqualTo("urn:bankrun:problem:insufficient-funds");
	}
}
