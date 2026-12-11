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

/** HTTP 423 withdrawal gate contract, driven by a {@code @Primary} fake port imported only by this class. */
@Import({TestcontainersConfiguration.class, WithdrawalGateTests.GatedBanksConfig.class})
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class WithdrawalGateTests {

	static final Set<Long> FAILED = ConcurrentHashMap.newKeySet();
	static final Set<Long> CLOSED = ConcurrentHashMap.newKeySet();

	@TestConfiguration(proxyBeanMethods = false)
	static class GatedBanksConfig {
		@Bean
		@Primary
		LiquidityPort gatedBanksPort() {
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
				public boolean isWithdrawalGateClosed(long bankId) {
					return CLOSED.contains(bankId);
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
	void closedGateAnswers423AndTheSameKeySucceedsAfterReopening() throws Exception {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		CLOSED.add(bank.bankId());
		String key = UUID.randomUUID().toString();

		HttpResponse<String> response = withdraw(customer, key, 100);

		assertThat(response.statusCode()).isEqualTo(423);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/problem+json");
		assertThat(response.headers().firstValue("Retry-After")).isEmpty();
		JsonNode node = JSON.readTree(response.body());
		assertThat(node.get("type").textValue()).isEqualTo("urn:bankrun:problem:withdrawal-gate-closed");
		assertThat(node.get("bankId").longValue()).isEqualTo(bank.bankId());
		assertThat(node.get("accountId").longValue()).isEqualTo(customer);

		CLOSED.remove(bank.bankId());
		HttpResponse<String> retry = withdraw(customer, key, 100);

		// 201, not a replay: nothing was persisted for the rejected attempt
		assertThat(retry.statusCode()).isEqualTo(201);
		assertThat(retry.headers().firstValue("Idempotent-Replayed")).isEmpty();
	}

	@Test
	void failedBankWinsOverClosedGate() throws Exception {
		BankAccounts bank = fixtures.newBank(10_000, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		CLOSED.add(bank.bankId());
		FAILED.add(bank.bankId());

		assertThat(withdraw(customer, UUID.randomUUID().toString(), 100).statusCode()).isEqualTo(503);
	}
}
