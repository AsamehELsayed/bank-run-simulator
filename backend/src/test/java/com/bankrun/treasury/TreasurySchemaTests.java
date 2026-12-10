package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.ledger.AccountType;
import com.bankrun.treasury.internal.AssetClass;
import com.bankrun.treasury.internal.AssetClassCatalog;
import com.bankrun.treasury.internal.persistence.BankTreasuryRepository;
import com.bankrun.treasury.internal.persistence.BankTreasuryRow;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Proves the V7 schema, seed data and repository with plain SQL / repositories only. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class TreasurySchemaTests {

	private static final String CHECK_VIOLATION = "23514";
	private static final String UNIQUE_VIOLATION = "23505";
	private static final String OBJECT_NOT_IN_STATE = "55000";

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private TransactionTemplate tx;

	@Autowired
	private AssetClassCatalog catalog;

	@Autowired
	private BankTreasuryRepository repository;

	@Test
	void assetClassSeedValuesAreExact() {
		assertSeed("CASH", "CASH_RESERVE", "0.000000", "0.000000", null, 0, 1);
		assertSeed("HQLA_L1", "HQLA_L1", "0.000000", "0.000000", null, 2, 2);
		assertSeed("HQLA_L2A", "HQLA_L2A", "0.150000", "0.050000", null, 24, 3);
		assertSeed("LOANS", "LOANS", "1.000000", "0.300000", "0.250000", 72, 5);
		assertThat(catalog.all()).hasSize(4);
	}

	@Test
	void catalogRejectsUnknownCode() {
		assertThatThrownBy(() -> catalog.get("BONDS")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void assetClassChecksAreEnforced() {
		assertCheck("INSERT INTO asset_class VALUES ('GOLD','X','0','0',NULL,0,9)");
		assertCheck("UPDATE asset_class SET haircut = '1.5' WHERE code = 'CASH'");
		assertCheck("UPDATE asset_class SET fire_sale_discount = '1' WHERE code = 'CASH'");
		assertCheck("UPDATE asset_class SET cb_haircut = '1' WHERE code = 'LOANS'");
		assertCheck("UPDATE asset_class SET liquidation_hours = -1 WHERE code = 'CASH'");
		assertThatThrownBy(() -> jdbc.update("UPDATE asset_class SET waterfall_rank = 1 WHERE code = 'LOANS'"))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(UNIQUE_VIOLATION));
	}

	@Test
	void failedIsTerminal() {
		long bank = newManagedBank();
		tx.executeWithoutResult(s -> repository.markFailed(bank, FailureReason.ILLIQUID, "k1"));

		BankTreasuryRow row = repository.findByBankId(bank).orElseThrow();
		assertThat(row.status()).isEqualTo(BankStatus.FAILED);
		assertThat(row.failureReason()).isEqualTo(FailureReason.ILLIQUID);
		assertThat(row.failedAt()).isNotNull();
		assertThat(row.failedByKey()).isEqualTo("k1");

		assertThatThrownBy(() -> jdbc.update(
				"UPDATE bank_treasury SET status='OPERATING', failure_reason=NULL, failed_at=NULL WHERE bank_id=?", bank))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(OBJECT_NOT_IN_STATE));
		assertThatThrownBy(() -> jdbc.update(
				"UPDATE bank_treasury SET failure_reason='INSOLVENT' WHERE bank_id=?", bank))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(OBJECT_NOT_IN_STATE));
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> repository.markFailed(bank, FailureReason.INSOLVENT, "k2")))
				.isInstanceOf(IllegalStateException.class);
		assertThat(repository.findByBankId(bank).orElseThrow().failureReason()).isEqualTo(FailureReason.ILLIQUID);
	}

	@Test
	void deleteIsForbidden() {
		long bank = newManagedBank();

		assertThatThrownBy(() -> jdbc.update("DELETE FROM bank_treasury WHERE bank_id = ?", bank))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(OBJECT_NOT_IN_STATE));
	}

	@Test
	void immutableColumnsAreProtected() {
		long bank = newManagedBank();
		long other = newAccount(bank, "CUSTOMER_DEPOSIT");

		assertThatThrownBy(() -> jdbc.update("UPDATE bank_treasury SET loans_account_id = ? WHERE bank_id = ?", other, bank))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(OBJECT_NOT_IN_STATE));
		assertThatThrownBy(() -> jdbc.update("UPDATE bank_treasury SET idempotency_key = 'zzz' WHERE bank_id = ?", bank))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(OBJECT_NOT_IN_STATE));
		assertThatThrownBy(() -> jdbc.update("UPDATE bank_treasury SET initial_equity_minor = 5 WHERE bank_id = ?", bank))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(OBJECT_NOT_IN_STATE));
	}

	@Test
	void statusReasonConsistencyIsChecked() {
		long bank = newManagedBank();

		assertCheck("UPDATE bank_treasury SET status='FAILED' WHERE bank_id = " + bank);
		assertCheck("UPDATE bank_treasury SET failure_reason='ILLIQUID' WHERE bank_id = " + bank);
		assertCheck("UPDATE bank_treasury SET failed_at=now() WHERE bank_id = " + bank);
	}

	@Test
	void profileChecksAreEnforced() {
		long bank = newManagedBank();

		assertCheck("UPDATE bank_treasury SET cb_penalty_rate = 1 WHERE bank_id = " + bank);
		assertCheck("UPDATE bank_treasury SET deposit_insurance_cap_minor = -1 WHERE bank_id = " + bank);
		// initial_equity_minor > 0 is checked on insert (the guard trigger fires first on UPDATE)
		long other = newBank();
		List<Long> a = newAccounts(other);
		BankTreasuryRow bad = new BankTreasuryRow(other, "EGP", "bt-" + UUID.randomUUID(), "0".repeat(64),
				BankStatus.OPERATING, null, null, null, true, new BigDecimal("0.010000"), 0L, 0L, a.get(0), a.get(1),
				a.get(2), a.get(3), a.get(4), a.get(5), a.get(6), a.get(7), List.of(a.get(8), a.get(9)));
		assertThatThrownBy(() -> repository.insert(bad))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(CHECK_VIOLATION));
	}

	@Test
	void duplicateIdempotencyKeyIsRejected() {
		long first = newManagedBank();
		String key = repository.findByBankId(first).orElseThrow().idempotencyKey();
		long bank = newBank();
		BankTreasuryRow row = rowFor(bank, key, newAccounts(bank));

		assertThatThrownBy(() -> repository.insert(row))
				.satisfies(e -> {
					assertThat(sqlState(e)).isEqualTo(UNIQUE_VIOLATION);
					assertThat(e).hasStackTraceContaining("ux_bank_treasury_idempotency_key");
				});
	}

	@Test
	void repositoryRoundTripsAndCbLever() {
		long bank = newManagedBank();

		BankTreasuryRow row = repository.findByBankId(bank).orElseThrow();
		assertThat(repository.findByKey(row.idempotencyKey())).contains(row);
		assertThat(row.status()).isEqualTo(BankStatus.OPERATING);
		assertThat(row.cbFacilityEnabled()).isTrue();
		assertThat(row.cbPenaltyRate()).isEqualByComparingTo("0.010000");
		assertThat(row.seedDepositAccountIds()).hasSize(2);
		assertThat(repository.findByBankId(-1)).isEmpty();

		tx.executeWithoutResult(s -> {
			assertThat(repository.lockSet(bank)).isPresent();
			repository.setCbEnabled(bank, false);
		});
		assertThat(repository.findByBankId(bank).orElseThrow().cbFacilityEnabled()).isFalse();
		assertThatThrownBy(() -> tx.executeWithoutResult(s -> repository.setCbEnabled(-1, true)))
				.isInstanceOf(IllegalStateException.class);
		assertThatCode(() -> tx.executeWithoutResult(s -> assertThat(repository.lockSet(-1)).isEmpty()))
				.doesNotThrowAnyException();
	}

	private void assertSeed(String code, String accountType, String haircut, String discount, String cbHaircut,
			int hours, int rank) {
		AssetClass c = catalog.get(code);
		assertThat(c.accountType()).isEqualTo(AccountType.valueOf(accountType));
		assertThat(c.haircut()).isEqualByComparingTo(new BigDecimal(haircut));
		assertThat(c.fireSaleDiscount()).isEqualByComparingTo(new BigDecimal(discount));
		if (cbHaircut == null) {
			assertThat(c.cbHaircut()).isNull();
		} else {
			assertThat(c.cbHaircut()).isEqualByComparingTo(new BigDecimal(cbHaircut));
		}
		assertThat(c.liquidationHours()).isEqualTo(hours);
		assertThat(c.waterfallRank()).isEqualTo(rank);

		Map<String, Object> row = jdbc.queryForMap("SELECT * FROM asset_class WHERE code = ?", code);
		assertThat(row.get("liquidation_hours")).isEqualTo(hours);
	}

	private void assertCheck(String sql) {
		assertThatThrownBy(() -> jdbc.update(sql))
				.satisfies(e -> assertThat(sqlState(e)).isEqualTo(CHECK_VIOLATION));
	}

	private long newManagedBank() {
		long bank = newBank();
		repository.insert(rowFor(bank, "bt-" + UUID.randomUUID(), newAccounts(bank)));
		return bank;
	}

	/** Creates the 8 bank-level accounts plus two customer deposit accounts; returns their ids in order. */
	private List<Long> newAccounts(long bank) {
		String[] types = {"CASH_RESERVE", "EQUITY", "HQLA_L1", "HQLA_L2A", "LOANS", "CB_BORROWING", "FIRE_SALE_LOSS",
				"CB_PENALTY_EXPENSE", "CUSTOMER_DEPOSIT", "CUSTOMER_DEPOSIT"};
		return java.util.Arrays.stream(types).map(t -> newAccount(bank, t)).toList();
	}

	private BankTreasuryRow rowFor(long bank, String key, List<Long> a) {
		return new BankTreasuryRow(bank, "EGP", key, "0".repeat(64), BankStatus.OPERATING, null, null, null, true,
				new BigDecimal("0.010000"), 25_000_000L, 2000L, a.get(0), a.get(1), a.get(2), a.get(3), a.get(4),
				a.get(5), a.get(6), a.get(7), List.of(a.get(8), a.get(9)));
	}

	private long newBank() {
		return jdbc.queryForObject("INSERT INTO bank (name, currency) VALUES (?, 'EGP') RETURNING id", Long.class,
				"bank-" + UUID.randomUUID());
	}

	private long newAccount(long bankId, String type) {
		return jdbc.queryForObject(
				"INSERT INTO account (bank_id, type, currency) VALUES (?, ?, 'EGP') RETURNING id", Long.class,
				bankId, type);
	}

	private static String sqlState(Throwable t) {
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c instanceof SQLException sql) {
				return sql.getSQLState();
			}
			if (c.getCause() == c) {
				break;
			}
		}
		throw new AssertionError("no SQLException in cause chain of " + t, t);
	}
}
