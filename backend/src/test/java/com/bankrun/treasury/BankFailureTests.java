package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

/** The FAILED state machine: terminal, one event, rejected afterwards, lever effect. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class BankFailureTests {

	@Autowired
	private TreasuryService treasury;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private ApplicationEvents events;

	private TreasuryFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new TreasuryFixtures(treasury);
	}

	private WithdrawalResult withdraw(long account, long minor, String key) {
		return withdrawals.withdraw(new WithdrawalCommand(account, Money.of(minor, "EGP"), key, "tester"));
	}

	private long entries(long bankId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ?", Long.class, bankId);
	}

	private long failedEvents(long bankId) {
		return events.stream(BankFailed.class).filter(e -> e.bankId() == bankId).count();
	}

	/** Scenario B: the first 9000 withdrawal settles and leaves the bank FAILED/INSOLVENT. */
	private CreatedBank insolventBank(String key) {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioB());
		assertThat(withdraw(bank.depositAccountIds().get(0), 9000, key).status()).isEqualTo(WithdrawalStatus.SETTLED);
		return bank;
	}

	@Test
	void insolventFailurePublishesExactlyOneEventAndRejectsLaterWithdrawals() {
		String key = "f-w1-" + TreasuryFixtures.uniqueKey();
		CreatedBank bank = insolventBank(key);

		assertThat(failedEvents(bank.bankId())).isEqualTo(1);
		BankFailed event = events.stream(BankFailed.class).filter(e -> e.bankId() == bank.bankId()).findFirst()
				.orElseThrow();
		assertThat(event.reason()).isEqualTo("INSOLVENT");
		assertThat(event.triggeredByKey()).isEqualTo("waterfall:" + key);
		assertThat(event.failedAt()).isNotNull();

		long before = entries(bank.bankId());
		for (int i = 0; i < 3; i++) {
			WithdrawalResult r = withdraw(bank.depositAccountIds().get(1), 100, "f-later-" + i + "-" + key);
			assertThat(r.status()).isEqualTo(WithdrawalStatus.REJECTED);
			assertThat(r.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
		}
		assertThat(entries(bank.bankId())).isEqualTo(before);
		assertThat(failedEvents(bank.bankId())).isEqualTo(1);

		LiquidityReport report = treasury.liquidity(bank.bankId());
		assertThat(report.status()).isEqualTo(BankStatus.FAILED);
		assertThat(report.failureReason()).isEqualTo(FailureReason.INSOLVENT);
		assertThat(report.failedAt()).isEqualTo(event.failedAt());
		assertThat(report.survivalHorizonHours()).isZero();
		assertThat(report.balanceSheetBalanced()).isTrue();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void failedIsTerminalInTheDatabase() {
		CreatedBank bank = insolventBank("f-term-" + TreasuryFixtures.uniqueKey());
		assertThatThrownBy(() -> jdbc.update(
				"UPDATE bank_treasury SET status = 'OPERATING', failure_reason = NULL, failed_at = NULL, "
						+ "failed_by_key = NULL WHERE bank_id = ?", bank.bankId()))
				.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("DELETE FROM bank_treasury WHERE bank_id = ?", bank.bankId()))
				.isInstanceOf(DataAccessException.class);
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.FAILED);
	}

	@Test
	void illiquidFailurePostsNothingPublishesOneEventAndReplaysTheSameRejection() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		// W1: shortfall 9000 = L1 2000 + L2A 3800 + CB 3200 (fee 32); net equity 1768, the bank survives
		WithdrawalResult first = withdraw(bank.depositAccountIds().get(2), 10000, "f-ill-" + TreasuryFixtures.uniqueKey());
		assertThat(first.status()).isEqualTo(WithdrawalStatus.SETTLED);
		String key = "f-ill2-" + TreasuryFixtures.uniqueKey();
		long before = entries(bank.bankId());
		WithdrawalResult rejected = withdraw(bank.depositAccountIds().get(1), 4500, key);
		// W2: CB capacity left 4268 gives x=4225 (fee 43), 275 short and no unencumbered loans -> ILLIQUID
		assertThat(rejected.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(rejected.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
		assertThat(entries(bank.bankId())).isEqualTo(before);
		assertThat(failedEvents(bank.bankId())).isEqualTo(1);
		assertThat(treasury.liquidity(bank.bankId()).failureReason()).isEqualTo(FailureReason.ILLIQUID);

		WithdrawalResult replay = withdraw(bank.depositAccountIds().get(1), 4500, key);
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.withReplayed(false)).isEqualTo(rejected);
		assertThat(failedEvents(bank.bankId())).isEqualTo(1);
	}

	@Test
	void disablingTheCentralBankSkipsTheCbStep() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		treasury.setCentralBankFacility(bank.bankId(), false);
		String key = "f-lever-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult w = withdraw(bank.depositAccountIds().get(2), 9000, key);
		assertThat(w.status()).isEqualTo(WithdrawalStatus.SETTLED);

		assertThat(jdbc.queryForList("SELECT idempotency_key FROM journal_entry WHERE bank_id = ? "
				+ "AND (idempotency_key LIKE ? OR idempotency_key = ?) ORDER BY id", String.class, bank.bankId(),
				"waterfall:" + key + "%", "withdrawal:" + key))
				.containsExactly("waterfall:" + key + ":l1", "waterfall:" + key + ":l2a",
						"waterfall:" + key + ":fire", "withdrawal:" + key);
		// loans sold at 30% discount: b=3143, loss 943; net equity 2000 - 200 - 943 = 857 > 0, bank survives
		assertThat(ledger.balanceOf(bank.accounts().loans()).balance().amountMinor()).isEqualTo(6857);
		assertThat(ledger.balanceOf(bank.accounts().cbBorrowing()).balance().amountMinor()).isZero();
		LiquidityReport r = treasury.liquidity(bank.bankId());
		assertThat(r.status()).isEqualTo(BankStatus.OPERATING);
		assertThat(r.centralBankFacilityEnabled()).isFalse();
		assertThat(r.equityMinor()).isEqualTo(857);
		assertThat(r.balanceSheetBalanced()).isTrue();
	}
}
