package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import com.bankrun.ledger.AccountService;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Derived journal keys (waterfall steps, seed deposits) must live in a namespace no client key can produce
 * (review finding: client key "K:l1" collided with the derived "withdrawal:K:l1").
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DerivedKeyNamespaceTests {

	@Autowired
	private TreasuryService treasury;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private AccountService accounts;

	@Autowired
	private JdbcTemplate jdbc;

	private TreasuryFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new TreasuryFixtures(treasury);
	}

	private WithdrawalResult withdraw(long account, long minor, String key) {
		return withdrawals.withdraw(new WithdrawalCommand(account, Money.of(minor, "EGP"), key, "tester"));
	}

	/** Scenario A bank: withdrawing 9000 from customer #3 sells L1 (derived step key suffix l1). */
	private void triggerL1Sale(String key) {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		assertThat(withdraw(bank.depositAccountIds().get(2), 9000, key).status()).isEqualTo(WithdrawalStatus.SETTLED);
	}

	/** A bank with plenty of cash: a plain approved withdrawal, no waterfall. */
	private WithdrawalResult plainWithdrawal(String key) {
		CreatedBank bank = fixtures.newManagedBank(
				TreasuryFixtures.command("cash " + TreasuryFixtures.uniqueKey(), 50000, 0, 0, 0, List.of(10000L), 0, true));
		return withdraw(bank.depositAccountIds().get(0), 100, key);
	}

	@Test
	void clientKeyEqualToDerivedStepKeyDoesNotCollide_waterfallFirst() {
		String k = "ns-" + TreasuryFixtures.uniqueKey();
		triggerL1Sale(k);
		assertThat(plainWithdrawal(k + ":l1").status()).isEqualTo(WithdrawalStatus.SETTLED);
	}

	@Test
	void clientKeyEqualToDerivedStepKeyDoesNotCollide_clientKeyFirst() {
		String k = "ns-" + TreasuryFixtures.uniqueKey();
		assertThat(plainWithdrawal(k + ":l1").status()).isEqualTo(WithdrawalStatus.SETTLED);
		triggerL1Sale(k);
	}

	@Test
	void clientDepositKeyCannotPreClaimSeedKey() {
		CreatedBank first = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		long nextBankId = first.bankId() + 1;
		// a client pre-claims the keys the next bank would use for its seed deposits (old and new spellings)
		accounts.deposit(first.depositAccountIds().get(0), Money.of(1, "EGP"), "bank-" + nextBankId + "-seed-0");
		CreateBankCommand cmd = TreasuryFixtures.scenarioA();
		accounts.deposit(first.depositAccountIds().get(0), Money.of(1, "EGP"), "seed:" + cmd.idempotencyKey() + ":0");
		CreatedBank second = fixtures.newManagedBank(cmd);
		assertThat(second.replayed()).isFalse();
		assertThat(treasury.status(second.bankId())).isEqualTo(BankStatus.OPERATING);
	}

	@Test
	void derivedKeysStayWithinTheJournalKeyLimitForTheLongestClientKey() {
		String longest = "x".repeat(255 - 6) + ":l1:l1"; // 255 chars
		assertThat(longest).hasSize(255);
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		assertThat(withdraw(bank.depositAccountIds().get(2), 9000, longest).status())
				.isEqualTo(WithdrawalStatus.SETTLED);
		assertThat(jdbc.queryForObject("SELECT MAX(char_length(idempotency_key)) FROM journal_entry WHERE bank_id = ?",
				Integer.class, bank.bankId())).isLessThanOrEqualTo(300);
	}
}
