package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.ledger.LedgerService;
import com.bankrun.treasury.CreateBankCommand;
import com.bankrun.treasury.CreatedBank;
import com.bankrun.treasury.TreasuryService;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class CustomerGenerationApiTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();
	private static final HttpClient client = HttpClient.newHttpClient();
	private static final String BODY = "{\"count\": 200, \"seed\": 5}";

	@LocalServerPort
	int port;

	@Autowired
	private TreasuryService treasury;
	@Autowired
	private LedgerService ledger;
	@Autowired
	private JdbcTemplate jdbc;

	private CreatedBank newBank() {
		return treasury.createBank(new CreateBankCommand("gen " + UUID.randomUUID(), Currency.getInstance("EGP"),
				1_000, 0, 0, 5_000, List.of(100L), 0, false, new BigDecimal("0.010000"), UUID.randomUUID().toString()));
	}

	private HttpResponse<String> generate(long bankId, String key, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(
						URI.create("http://localhost:" + port + "/api/banks/" + bankId + "/customers:generate"))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body));
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void generatesOnceAndReplays() throws Exception {
		CreatedBank bank = newBank();
		long cashBefore = treasury.liquidity(bank.bankId()).cashMinor();
		String key = UUID.randomUUID().toString();

		HttpResponse<String> first = generate(bank.bankId(), key, BODY);
		HttpResponse<String> replay = generate(bank.bankId(), key, BODY);

		assertThat(first.statusCode()).isEqualTo(201);
		assertThat(replay.statusCode()).isEqualTo(200);
		assertThat(replay.body()).isEqualTo(first.body());
		long total = JSON.readTree(first.body()).get("totalDepositsMinor").longValue();
		assertThat(treasury.liquidity(bank.bankId()).cashMinor()).isEqualTo(cashBefore + total);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM sim_customer WHERE bank_id = ?", Integer.class,
				bank.bankId())).isEqualTo(200);
		assertThat(generate(bank.bankId(), key, "{\"count\": 201, \"seed\": 5}").statusCode()).isEqualTo(422);
	}

	@Test
	void rejectsBadRequests() throws Exception {
		CreatedBank bank = newBank();

		assertThat(generate(bank.bankId(), null, BODY).statusCode()).isEqualTo(400);
		assertThat(generate(bank.bankId(), UUID.randomUUID().toString(), "{\"count\": 0, \"seed\": 5}").statusCode())
				.isEqualTo(400);
		assertThat(generate(bank.bankId(), UUID.randomUUID().toString(), "{\"count\": 1.5, \"seed\": 5}")
				.statusCode()).isEqualTo(400);
		assertThat(generate(999_999_999L, UUID.randomUUID().toString(), BODY).statusCode()).isEqualTo(404);
	}

	@Test
	void concurrentRequestsWithOneKeyCreateOneGeneration() throws Exception {
		CreatedBank bank = newBank();
		String key = UUID.randomUUID().toString();
		List<Integer> statuses = new ArrayList<>();
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<HttpResponse<String>>> futures = new ArrayList<>();
			for (int i = 0; i < 10; i++) {
				futures.add(pool.submit(() -> generate(bank.bankId(), key, BODY)));
			}
			for (Future<HttpResponse<String>> future : futures) {
				statuses.add(future.get().statusCode());
			}
		}

		assertThat(statuses).containsOnlyOnce(201).allMatch(s -> s == 200 || s == 201);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM sim_customer WHERE bank_id = ?", Integer.class,
				bank.bankId())).isEqualTo(200);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}
}
