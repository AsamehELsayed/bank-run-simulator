package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** Same-key races at service and HTTP level against a real PostgreSQL. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class IdempotencyRaceTests {

	@LocalServerPort
	int port;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	@Autowired
	private JdbcTemplate jdbc;

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	/** Runs all callables on virtual threads released together by a latch; returns one outcome per callable. */
	private static <T> List<Outcome<T>> raceAll(List<Callable<T>> calls) throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Outcome<T>>> futures = new ArrayList<>();
		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (Callable<T> call : calls) {
				futures.add(executor.submit(() -> {
					start.await();
					try {
						return new Outcome<>(call.call(), null);
					}
					catch (Throwable t) {
						return new Outcome<>(null, t);
					}
				}));
			}
			start.countDown();
			List<Outcome<T>> outcomes = new ArrayList<>();
			for (Future<Outcome<T>> f : futures) {
				outcomes.add(f.get());
			}
			return outcomes;
		}
	}

	private record Outcome<T>(T value, Throwable error) {}

	@Test
	@Timeout(120)
	void hundredKeysTimesTenConcurrentCallsSettleExactlyOncePerKey() throws Exception {
		LedgerFixtures fixtures = new LedgerFixtures(accounts);
		BankAccounts bank = fixtures.newBank(100_000_000L, "EGP");
		long initial = 1_000_000L;
		long customer = fixtures.newFundedCustomer(bank, initial);

		SplittableRandom random = new SplittableRandom(7);
		int keyCount = 100;
		int perKey = 10;
		String[] keys = new String[keyCount];
		long[] amounts = new long[keyCount];
		long sum = 0;
		for (int i = 0; i < keyCount; i++) {
			keys[i] = UUID.randomUUID().toString();
			amounts[i] = 1 + random.nextLong(1000);
			sum += amounts[i];
		}
		List<Callable<WithdrawalResult>> calls = new ArrayList<>();
		List<Integer> callKey = new ArrayList<>();
		for (int r = 0; r < perKey; r++) {
			for (int i = 0; i < keyCount; i++) {
				final int k = i;
				callKey.add(k);
				calls.add(() -> withdrawals.withdraw(
						new WithdrawalCommand(customer, egp(amounts[k]), keys[k], "race-test")));
			}
		}

		List<Outcome<WithdrawalResult>> outcomes = raceAll(calls);

		Map<Integer, List<WithdrawalResult>> byKey = new TreeMap<>();
		for (int i = 0; i < outcomes.size(); i++) {
			Outcome<WithdrawalResult> o = outcomes.get(i);
			assertThat(o.error()).as("call %d", i).isNull();
			byKey.computeIfAbsent(callKey.get(i), x -> new ArrayList<>()).add(o.value());
		}
		assertThat(byKey).hasSize(keyCount);
		byKey.forEach((k, results) -> {
			assertThat(results).hasSize(perKey);
			WithdrawalResult first = results.get(0).withReplayed(false);
			assertThat(results).allSatisfy(r -> {
				assertThat(r.withReplayed(false)).isEqualTo(first);
				assertThat(r.status()).isEqualTo(WithdrawalStatus.SETTLED);
			});
			assertThat(results.stream().filter(r -> !r.replayed()).count()).as("key %d", k).isEqualTo(1);
		});

		List<String> keyList = List.of(keys);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal_request WHERE account_id = ?", Long.class,
				customer)).isEqualTo(100L);
		List<String> stored = jdbc.queryForList(
				"SELECT idempotency_key FROM withdrawal_request WHERE account_id = ?", String.class, customer);
		assertThat(new HashSet<>(stored)).hasSize(100).containsExactlyInAnyOrderElementsOf(keyList);
		assertThat(ledger.balanceOf(customer).balance().amountMinor()).isEqualTo(initial - sum);
		assertThat(jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'", Long.class,
				bank.bankId())).isEqualTo(100L);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	@Timeout(120)
	void fiftyConcurrentIdenticalHttpPostsYieldOne201And49Replays() throws Exception {
		LedgerFixtures fixtures = new LedgerFixtures(accounts);
		BankAccounts bank = fixtures.newBank(10_000_000L, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 100_000L);
		String key = UUID.randomUUID().toString();
		HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
		HttpRequest request = HttpRequest.newBuilder(
						URI.create("http://localhost:" + port + "/api/accounts/" + customer + "/withdrawals"))
				.timeout(Duration.ofSeconds(60))
				.header("Content-Type", "application/json")
				.header("Idempotency-Key", key)
				.POST(HttpRequest.BodyPublishers.ofString("{\"amountMinor\": 1234, \"currency\": \"EGP\"}"))
				.build();
		List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
		for (int i = 0; i < 50; i++) {
			calls.add(() -> client.send(request, HttpResponse.BodyHandlers.ofString()));
		}

		List<Outcome<HttpResponse<String>>> outcomes = raceAll(calls);

		List<HttpResponse<String>> responses = new ArrayList<>();
		for (Outcome<HttpResponse<String>> o : outcomes) {
			assertThat(o.error()).isNull();
			responses.add(o.value());
		}
		assertThat(responses.stream().filter(r -> r.statusCode() == 201).count()).isEqualTo(1);
		assertThat(responses.stream().filter(r -> r.statusCode() == 200).count()).isEqualTo(49);
		Set<String> bodies = new HashSet<>();
		responses.forEach(r -> bodies.add(r.body()));
		assertThat(bodies).as("byte-identical bodies").hasSize(1);
		assertThat(jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'", Long.class,
				bank.bankId())).isEqualTo(1L);
		assertThat(ledger.balanceOf(customer).balance().amountMinor()).isEqualTo(100_000L - 1_234L);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	@Timeout(120)
	void sameKeyOnTwoAccountsSettlesOnceAndTheOtherIsKeyReused() throws Exception {
		LedgerFixtures fixtures = new LedgerFixtures(accounts);
		BankAccounts bank = fixtures.newBank(10_000_000L, "EGP");
		long a = fixtures.newFundedCustomer(bank, 10_000L);
		long b = fixtures.newFundedCustomer(bank, 10_000L);

		for (int round = 0; round < 20; round++) {
			String key = UUID.randomUUID().toString();
			List<Callable<WithdrawalResult>> calls = List.of(
					() -> withdrawals.withdraw(new WithdrawalCommand(a, egp(100), key, "race-test")),
					() -> withdrawals.withdraw(new WithdrawalCommand(b, egp(100), key, "race-test")));

			List<Outcome<WithdrawalResult>> outcomes = raceAll(calls);

			List<Outcome<WithdrawalResult>> ok = outcomes.stream().filter(o -> o.error() == null).toList();
			List<Outcome<WithdrawalResult>> failed = outcomes.stream().filter(o -> o.error() != null).toList();
			assertThat(ok).as("round %d", round).hasSize(1);
			assertThat(ok.get(0).value().status()).isEqualTo(WithdrawalStatus.SETTLED);
			assertThat(ok.get(0).value().replayed()).isFalse();
			assertThat(failed).hasSize(1);
			assertThat(failed.get(0).error()).isInstanceOf(IdempotencyKeyReusedException.class);
			assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal_request WHERE idempotency_key = ?",
					Long.class, key)).isEqualTo(1L);
		}
		long balanceA = ledger.balanceOf(a).balance().amountMinor();
		long balanceB = ledger.balanceOf(b).balance().amountMinor();
		assertThat(balanceA + balanceB).isEqualTo(20_000L - 20 * 100L);
		assertThat(jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'", Long.class,
				bank.bankId())).isEqualTo(20L);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}
}
