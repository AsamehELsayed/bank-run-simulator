package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.ledger.DuplicateIdempotencyKeyException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.ledger.LedgerService;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Currency;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** {@link TreasuryService#createBulkBank} and the reserved {@code sim:} key namespace against PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BulkBankTests {

	private static final Currency EGP = Currency.getInstance("EGP");

	@Autowired
	private TreasuryService treasury;
	@Autowired
	private BatchLedgerService batches;
	@Autowired
	private LedgerService ledger;
	@Autowired
	private JdbcTemplate jdbc;

	private static String simKey() {
		return "sim:test:" + UUID.randomUUID();
	}

	private static long[] deposits(int n, long seed) {
		SplittableRandom random = new SplittableRandom(seed);
		long[] deposits = new long[n];
		for (int i = 0; i < n; i++) {
			deposits[i] = 1 + random.nextLong(1_000_000);
		}
		return deposits;
	}

	/** Cash, L1, L2A and loans of 10 / 10 / 20 / 70 percent of the deposits (plus 1, so equity is positive). */
	private static BulkBankCommand command(long[] deposits, String key, String prefix, Long simRunId) {
		long total = Arrays.stream(deposits).sum();
		return new BulkBankCommand("Bulk bank", EGP, total / 10 + 1, total / 10, total / 5, total / 10 * 7, deposits,
				500_000, true, new BigDecimal("0.010000"), key, prefix, simRunId);
	}

	private long banks() {
		return jdbc.queryForObject("SELECT count(*) FROM bank", Long.class);
	}

	@Test
	void createsTenThousandDepositsInOneBankThatReconciles() {
		long[] requested = deposits(10_000, 7);
		BulkBankCommand c = command(requested, simKey(), simKey() + ":open:", 4242L);

		CreatedBulkBank bank = treasury.createBulkBank(c);

		assertThat(bank.depositAccountIds()).hasSize(10_000);
		for (int i = 1; i < requested.length; i++) {
			assertThat(bank.depositAccountIds()[i]).isGreaterThan(bank.depositAccountIds()[i - 1]);
		}
		assertThat(batches.balancesOf(bank.depositAccountIds())).containsExactly(requested);
		long total = Arrays.stream(requested).sum();
		long assets = c.cashMinor() + c.hqlaL1Minor() + c.hqlaL2aMinor() + c.loansMinor();
		assertThat(bank.initialEquityMinor()).isEqualTo(assets - total);
		assertThat(bank.currency()).isEqualTo("EGP");
		LiquidityReport report = treasury.liquidity(bank.bankId());
		assertThat(report.cashMinor()).isEqualTo(c.cashMinor());
		assertThat(report.customerDepositsMinor()).isEqualTo(total);
		assertThat(report.equityMinor()).isEqualTo(assets - total);
		assertThat(ledger.balanceSheet(bank.bankId()).balanced()).isTrue();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
		assertThat(jdbc.queryForObject(
				"SELECT cardinality(seed_deposit_account_ids) FROM bank_treasury WHERE bank_id = ?", Integer.class,
				bank.bankId())).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM journal_entry WHERE bank_id = ? AND kind <> 'CAPITAL' "
				+ "AND sim_run_id = 4242 AND sim_time = 0", Long.class, bank.bankId())).isEqualTo(10_001L);
		assertThat(jdbc.queryForObject(
				"SELECT count(*) FROM journal_entry WHERE bank_id = ? AND idempotency_key = ?", Long.class,
				bank.bankId(), c.depositKeyPrefix() + "9999")).isEqualTo(1L);
	}

	@Test
	void aDuplicateKeyThrowsAndLeavesNothing() {
		String key = simKey();
		treasury.createBulkBank(command(deposits(3, 1), key, simKey() + ":", null));
		long before = banks();

		assertThatThrownBy(() -> treasury.createBulkBank(command(deposits(3, 1), key, simKey() + ":", null)))
				.isInstanceOf(DuplicateIdempotencyKeyException.class);
		assertThat(banks()).isEqualTo(before);
	}

	@Test
	void aDuplicateDepositPrefixRollsTheWholeBankBack() {
		String prefix = simKey() + ":";
		treasury.createBulkBank(command(deposits(3, 1), simKey(), prefix, null));
		long before = banks();

		assertThatThrownBy(() -> treasury.createBulkBank(command(deposits(3, 2), simKey(), prefix, null)))
				.isInstanceOf(DuplicateIdempotencyKeyException.class);
		assertThat(banks()).isEqualTo(before);
	}

	@Test
	void theSimPrefixIsReservedForTheRun() {
		long before = banks();

		assertThatThrownBy(() -> treasury.createBank(TreasuryFixtures.withKey(TreasuryFixtures.scenarioA(), "sim:x")))
				.isInstanceOf(InvalidIdempotencyKeyException.class);
		assertThatThrownBy(() -> treasury.createBulkBank(command(deposits(2, 1), "x", simKey() + ":", null)))
				.isInstanceOf(InvalidIdempotencyKeyException.class);
		assertThatThrownBy(() -> treasury.createBulkBank(command(deposits(2, 1), simKey(), "gen:x:", null)))
				.isInstanceOf(InvalidIdempotencyKeyException.class);
		assertThat(banks()).isEqualTo(before);
	}

	@Test
	void invalidSheetsAreRejectedBeforeAnythingIsWritten() {
		long before = banks();
		BulkBankCommand insolvent = new BulkBankCommand("x", EGP, 100, 0, 0, 0, new long[] {100}, 0, true, null,
				simKey(), simKey() + ":", null);
		BulkBankCommand overflow = new BulkBankCommand("x", EGP, 100, 0, 0, 0, new long[] {Long.MAX_VALUE, 1}, 0,
				true, null, simKey(), simKey() + ":", null);

		assertThatThrownBy(() -> treasury.createBulkBank(insolvent)).isInstanceOf(InvalidBalanceSheetException.class);
		assertThatThrownBy(() -> treasury.createBulkBank(overflow)).isInstanceOf(InvalidBalanceSheetException.class);
		assertThatThrownBy(() -> treasury.createBulkBank(command(new long[0], simKey(), simKey() + ":", null)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> treasury.createBulkBank(command(new long[] {5, 0}, simKey(), simKey() + ":", null)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThat(banks()).isEqualTo(before);
	}

	@Test
	void hundredThousandCustomerBankTiming() {
		BulkBankCommand c = command(deposits(100_000, 11), simKey(), simKey() + ":", null);

		long start = System.nanoTime();
		CreatedBulkBank bank = treasury.createBulkBank(c);
		System.out.println("M3_METRIC bulk_bank_100k_ms=" + (System.nanoTime() - start) / 1_000_000);

		assertThat(bank.depositAccountIds()).hasSize(100_000);
	}
}
