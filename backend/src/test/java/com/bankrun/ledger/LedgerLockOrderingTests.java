package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Proves the ascending-id locking order with real concurrent transactions: two accounts are hammered in both
 * directions with the postings listed in random order. If locks followed the list order instead of the id order,
 * PostgreSQL would report deadlocks (or lock timeouts) here.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerLockOrderingTests {

	private static final long SEED = 20260101L;
	private static final int TASKS = 200;
	private static final long START_BALANCE = 1_000_000;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	@Autowired
	private TransactionTemplate tx;

	private record Task(String key, boolean aToB, boolean reversePostingOrder, long amount) {}

	@Test
	@Timeout(120)
	void concurrentTransfersInBothDirectionsNeverDeadlock() throws Exception {
		LedgerFixtures fixtures = new LedgerFixtures(accounts);
		BankAccounts bank = fixtures.newBank(10_000_000, "EGP");
		long a = fixtures.newFundedCustomer(bank, START_BALANCE);
		long b = fixtures.newFundedCustomer(bank, START_BALANCE);

		// all randomness is generated up-front from the seed
		SplittableRandom random = new SplittableRandom(SEED);
		List<Task> tasks = new ArrayList<>();
		for (int i = 0; i < TASKS; i++) {
			tasks.add(new Task("lock-order:" + LedgerFixtures.uniqueKey(), random.nextBoolean(),
					random.nextBoolean(), 1 + random.nextLong(50)));
		}

		ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
		CountDownLatch ready = new CountDownLatch(TASKS);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(TASKS);

		try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (Task task : tasks) {
				executor.submit(() -> {
					try {
						ready.countDown();
						start.await();
						long from = task.aToB() ? a : b;
						long to = task.aToB() ? b : a;
						// debit the payer's deposit account (balance goes down), credit the payee's
						NewPosting debit = new NewPosting(from, Money.of(task.amount(), "EGP"));
						NewPosting credit = new NewPosting(to, Money.of(-task.amount(), "EGP"));
						List<NewPosting> postings = task.reversePostingOrder()
								? List.of(credit, debit) : List.of(debit, credit);
						NewEntry entry = new NewEntry(bank.bankId(), EntryKind.DEPOSIT, task.key(), "lock-test",
								postings, null, null);
						tx.execute(s -> ledger.post(entry));
					} catch (Throwable t) {
						failures.add(t);
					} finally {
						done.countDown();
					}
				});
			}
			assertThat(ready.await(60, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			assertThat(done.await(100, TimeUnit.SECONDS)).isTrue();
		}

		// no deadlocks, no lock timeouts, no other failure (balances never get near zero, so no overdrafts)
		assertThat(failures).isEmpty();

		long balanceA = ledger.balanceOf(a).balance().amountMinor();
		long balanceB = ledger.balanceOf(b).balance().amountMinor();
		long expectedA = START_BALANCE;
		for (Task task : tasks) {
			expectedA = task.aToB() ? Math.subtractExact(expectedA, task.amount())
					: Math.addExact(expectedA, task.amount());
		}
		assertThat(Math.addExact(balanceA, balanceB)).isEqualTo(2 * START_BALANCE);
		assertThat(balanceA).isEqualTo(expectedA);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}
}
