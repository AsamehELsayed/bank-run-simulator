package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.ledger.AccountService;
import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.BalanceSheet;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** createBank, liquidity report and the lever against a real PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TreasuryServiceTests {

	@Autowired
	private TreasuryService treasury;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private AccountService accounts;

	@Autowired
	private JdbcTemplate jdbc;

	private TreasuryFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new TreasuryFixtures(treasury);
	}

	private long balance(long accountId) {
		return ledger.balanceOf(accountId).balance().amountMinor();
	}

	@Test
	void createsScenarioAThroughLedgerEntriesOnly() {
		CreateBankCommand cmd = TreasuryFixtures.scenarioA();
		CreatedBank bank = fixtures.newManagedBank(cmd);

		assertThat(bank.replayed()).isFalse();
		assertThat(bank.initialEquityMinor()).isEqualTo(2000);
		assertThat(bank.currency()).isEqualTo("EGP");
		assertThat(bank.name()).isEqualTo(cmd.name());
		BankAccountIds a = bank.accounts();
		assertThat(balance(a.cashReserve())).isEqualTo(1000);
		assertThat(balance(a.hqlaL1())).isEqualTo(2000);
		assertThat(balance(a.hqlaL2a())).isEqualTo(4000);
		assertThat(balance(a.loans())).isEqualTo(10000);
		assertThat(balance(a.equity())).isEqualTo(2000);
		assertThat(balance(a.cbBorrowing())).isZero();
		assertThat(balance(a.fireSaleLoss())).isZero();
		assertThat(balance(a.cbPenaltyExpense())).isZero();
		assertThat(bank.depositAccountIds()).hasSize(3);
		assertThat(bank.depositAccountIds().stream().map(this::balance).toList()).containsExactly(500L, 4500L, 10000L);

		BalanceSheet sheet = ledger.balanceSheet(bank.bankId());
		assertThat(sheet.balanced()).isTrue();
		assertThat(sheet.equity().amountMinor()).isEqualTo(2000);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.OPERATING);

		List<Map<String, Object>> entries = jdbc.queryForList(
				"SELECT kind, idempotency_key FROM journal_entry WHERE bank_id = ? ORDER BY id", bank.bankId());
		assertThat(entries.stream().map(e -> e.get("kind")).toList())
				.containsExactly("CAPITAL", "DEPOSIT", "DEPOSIT", "DEPOSIT", "ASSET_PURCHASE");
		assertThat(entries.get(0).get("idempotency_key")).isEqualTo("capital:" + cmd.idempotencyKey());
		assertThat(entries.get(1).get("idempotency_key")).isEqualTo("seed:" + cmd.idempotencyKey() + ":0");
		assertThat(entries.get(4).get("idempotency_key")).isEqualTo("bank-" + bank.bankId() + ":asset-purchase");
	}

	@Test
	void skipsAssetPurchaseWhenOnlyCash() {
		CreatedBank bank = fixtures.newManagedBank(
				TreasuryFixtures.command("cash only " + TreasuryFixtures.uniqueKey(), 5000, 0, 0, 0, List.of(1000L), 0,
						true));
		assertThat(balance(bank.accounts().cashReserve())).isEqualTo(5000);
		assertThat(jdbc.queryForObject(
				"SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'ASSET_PURCHASE'", Long.class,
				bank.bankId())).isZero();
		assertThat(ledger.balanceSheet(bank.bankId()).balanced()).isTrue();
	}

	@Test
	void replayReturnsTheSameBankWithoutNewEntries() {
		CreateBankCommand cmd = TreasuryFixtures.scenarioA();
		CreatedBank first = treasury.createBank(cmd);
		long entriesBefore = entryCount(first.bankId());
		CreatedBank second = treasury.createBank(cmd);

		assertThat(second.replayed()).isTrue();
		assertThat(second).usingRecursiveComparison().ignoringFields("replayed").isEqualTo(first);
		assertThat(entryCount(first.bankId())).isEqualTo(entriesBefore);
	}

	@Test
	void sameKeyWithDifferentPayloadIsRejected() {
		CreateBankCommand cmd = TreasuryFixtures.scenarioA();
		treasury.createBank(cmd);
		CreateBankCommand other = TreasuryFixtures.command(cmd.name(), 1001, 2000, 4000, 10000,
				List.of(500L, 4500L, 10000L), 1000, true);
		assertThatThrownBy(() -> treasury.createBank(TreasuryFixtures.withKey(other, cmd.idempotencyKey())))
				.isInstanceOf(IdempotencyKeyReusedException.class);
	}

	@Test
	void equityNotPositiveIsRejectedAndNothingPersists() {
		// assets 3000, deposits 3000 -> equity 0
		CreateBankCommand cmd = TreasuryFixtures.command("zero equity", 1000, 2000, 0, 0, List.of(3000L), 0, true);
		assertThatThrownBy(() -> treasury.createBank(cmd)).isInstanceOf(InvalidBalanceSheetException.class);
		CreateBankCommand negative = TreasuryFixtures.command("neg equity", 1000, 0, 0, 0, List.of(3000L), 0, true);
		assertThatThrownBy(() -> treasury.createBank(negative)).isInstanceOf(InvalidBalanceSheetException.class);
		CreateBankCommand overflow = TreasuryFixtures.command("overflow", Long.MAX_VALUE, 1, 0, 0, List.of(1L), 0, true);
		assertThatThrownBy(() -> treasury.createBank(overflow)).isInstanceOf(InvalidBalanceSheetException.class);
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bank_treasury WHERE idempotency_key IN (?, ?, ?)",
				Long.class, cmd.idempotencyKey(), negative.idempotencyKey(), overflow.idempotencyKey())).isZero();
	}

	@Test
	void malformedInputIsRejected() {
		CreateBankCommand ok = TreasuryFixtures.scenarioA();
		assertThatThrownBy(() -> treasury.createBank(TreasuryFixtures.withKey(ok, "")))
				.isInstanceOf(InvalidIdempotencyKeyException.class);
		assertThatThrownBy(() -> treasury.createBank(TreasuryFixtures.command("n", -1, 2000, 0, 0, List.of(1L), 0, true)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> treasury.createBank(TreasuryFixtures.command("n", 100, 0, 0, 0, List.of(0L), 0, true)))
				.isInstanceOf(IllegalArgumentException.class);
		List<Long> tooMany = new ArrayList<>();
		for (int i = 0; i < 1001; i++) {
			tooMany.add(1L);
		}
		assertThatThrownBy(() -> treasury
				.createBank(TreasuryFixtures.command("n", 100_000, 0, 0, 0, tooMany, 0, true)))
				.isInstanceOf(IllegalArgumentException.class);
		CreateBankCommand badRate = new CreateBankCommand(ok.name(), ok.currency(), ok.cashMinor(), ok.hqlaL1Minor(),
				ok.hqlaL2aMinor(), ok.loansMinor(), ok.depositsMinor(), ok.depositInsuranceCapMinor(), true,
				new BigDecimal("0.0100001"), TreasuryFixtures.uniqueKey());
		assertThatThrownBy(() -> treasury.createBank(badRate)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void sameKeyRaceOf20ThreadsCreatesOneBank() throws Exception {
		CreateBankCommand cmd = TreasuryFixtures.scenarioA();
		int n = 20;
		CountDownLatch go = new CountDownLatch(1);
		try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
			List<Future<CreatedBank>> futures = new ArrayList<>();
			for (int i = 0; i < n; i++) {
				futures.add(pool.submit(() -> {
					go.await();
					return treasury.createBank(cmd);
				}));
			}
			go.countDown();
			Set<Long> bankIds = new HashSet<>();
			int originals = 0;
			for (Future<CreatedBank> f : futures) {
				CreatedBank b = f.get();
				bankIds.add(b.bankId());
				if (!b.replayed()) {
					originals++;
				}
			}
			assertThat(bankIds).hasSize(1);
			assertThat(originals).isEqualTo(1);
		}
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bank_treasury WHERE idempotency_key = ?", Long.class,
				cmd.idempotencyKey())).isEqualTo(1);
		long bankId = jdbc.queryForObject("SELECT bank_id FROM bank_treasury WHERE idempotency_key = ?", Long.class,
				cmd.idempotencyKey());
		assertThat(ledger.reconcile(bankId).clean()).isTrue();
		assertThat(ledger.balanceSheet(bankId).balanced()).isTrue();
	}

	@Test
	void liquidityMatchesExample1AtCreation() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		LiquidityReport r = treasury.liquidity(bank.bankId());

		assertThat(r.status()).isEqualTo(BankStatus.OPERATING);
		assertThat(r.failureReason()).isNull();
		assertThat(r.failedAt()).isNull();
		assertThat(r.cashMinor()).isEqualTo(1000);
		assertThat(r.hqlaL1Minor()).isEqualTo(2000);
		assertThat(r.hqlaL2aMinor()).isEqualTo(4000);
		assertThat(r.loansMinor()).isEqualTo(10000);
		assertThat(r.totalAssetsMinor()).isEqualTo(17000);
		assertThat(r.customerDepositsMinor()).isEqualTo(15000);
		assertThat(r.insuredDepositsMinor()).isEqualTo(2500);
		assertThat(r.uninsuredDepositsMinor()).isEqualTo(12500);
		assertThat(r.cbBorrowingMinor()).isZero();
		assertThat(r.realizedLossesMinor()).isZero();
		assertThat(r.equityMinor()).isEqualTo(2000);
		assertThat(r.hqlaAfterHaircutMinor()).isEqualTo(5000);
		assertThat(r.netOutflows30dMinor()).isEqualTo(3250);
		assertThat(r.lcr()).isEqualByComparingTo("1.538461");
		assertThat(r.lcr().scale()).isEqualTo(6);
		assertThat(r.lcrCompliant()).isTrue();
		assertThat(r.survivalHorizonHours()).isEqualTo(720);
		assertThat(r.survivalHorizonCapped()).isTrue();
		assertThat(r.centralBankFacilityEnabled()).isTrue();
		assertThat(r.cbPenaltyRate()).isEqualByComparingTo("0.010000");
		assertThat(r.depositInsuranceCapMinor()).isEqualTo(1000);
		assertThat(r.balanceSheetBalanced()).isTrue();
	}

	@Test
	void unknownOrUnmanagedBankIsNotFound() {
		assertThatThrownBy(() -> treasury.liquidity(987_654_321L)).isInstanceOf(BankNotFoundException.class);
		assertThatThrownBy(() -> treasury.status(987_654_321L)).isInstanceOf(BankNotFoundException.class);
		assertThatThrownBy(() -> treasury.setCentralBankFacility(987_654_321L, false))
				.isInstanceOf(BankNotFoundException.class);
		long unmanaged = accounts.openBank("m1 bank " + TreasuryFixtures.uniqueKey(),
				com.bankrun.common.Money.of(1000, "EGP"), TreasuryFixtures.uniqueKey()).bankId();
		assertThatThrownBy(() -> treasury.liquidity(unmanaged)).isInstanceOf(BankNotFoundException.class);
	}

	@Test
	void leverIsPersistedAndShownInTheReport() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		treasury.setCentralBankFacility(bank.bankId(), false);
		assertThat(treasury.liquidity(bank.bankId()).centralBankFacilityEnabled()).isFalse();
		treasury.setCentralBankFacility(bank.bankId(), true);
		assertThat(treasury.liquidity(bank.bankId()).centralBankFacilityEnabled()).isTrue();
	}

	private long entryCount(long bankId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ?", Long.class, bankId);
	}
}
