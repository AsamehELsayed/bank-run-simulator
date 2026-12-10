package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import com.bankrun.ledger.LedgerService;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** Scenarios A, B and E of the M2 plan executed end to end through WithdrawalService against PostgreSQL. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WaterfallExecutionTests {

	@Autowired
	private TreasuryService treasury;

	@Autowired
	private WithdrawalService withdrawals;

	@Autowired
	private LedgerService ledger;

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

	private WithdrawalResult withdraw(long account, long minor, String key) {
		return withdrawals.withdraw(new WithdrawalCommand(account, Money.of(minor, "EGP"), key, "tester"));
	}

	/** (kind, key) of the entries of one withdrawal, in posting order. */
	private List<Map<String, Object>> entriesOf(long bankId, String key) {
		return jdbc.queryForList("SELECT kind, idempotency_key FROM journal_entry WHERE bank_id = ? "
				+ "AND (idempotency_key LIKE ? OR idempotency_key = ?) ORDER BY id", bankId, "waterfall:" + key + "%",
				"withdrawal:" + key);
	}

	private static void assertEntry(Map<String, Object> e, String kind, String key) {
		assertThat(e.get("kind")).isEqualTo(kind);
		assertThat(e.get("idempotency_key")).isEqualTo(key);
	}

	private void assertSheet(CreatedBank bank, long cash, long l1, long l2a, long loans, long cb, long netEquity,
			long deposits) {
		BankAccountIds a = bank.accounts();
		assertThat(balance(a.cashReserve())).as("cash").isEqualTo(cash);
		assertThat(balance(a.hqlaL1())).as("L1").isEqualTo(l1);
		assertThat(balance(a.hqlaL2a())).as("L2A").isEqualTo(l2a);
		assertThat(balance(a.loans())).as("loans").isEqualTo(loans);
		assertThat(balance(a.cbBorrowing())).as("CB").isEqualTo(cb);
		long net = balance(a.equity()) - balance(a.fireSaleLoss()) - balance(a.cbPenaltyExpense());
		assertThat(net).as("net equity").isEqualTo(netEquity);
		long sumDeposits = bank.depositAccountIds().stream().mapToLong(this::balance).sum();
		assertThat(sumDeposits).as("deposits").isEqualTo(deposits);
		assertThat(ledger.balanceSheet(bank.bankId()).balanced()).isTrue();
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void scenarioA_cbOn_endsIlliquid() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioA());
		long c1 = bank.depositAccountIds().get(0);
		long c2 = bank.depositAccountIds().get(1);
		long c3 = bank.depositAccountIds().get(2);
		BankAccountIds a = bank.accounts();

		// W1: 9000 from #3 -> L1, L2A, CB
		String k1 = "a-w1-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult w1 = withdraw(c3, 9000, k1);
		assertThat(w1.status()).isEqualTo(WithdrawalStatus.SETTLED);
		List<Map<String, Object>> e1 = entriesOf(bank.bankId(), k1);
		assertThat(e1).hasSize(4);
		assertEntry(e1.get(0), "ASSET_SALE", "waterfall:" + k1 + ":l1");
		assertEntry(e1.get(1), "ASSET_SALE", "waterfall:" + k1 + ":l2a");
		assertEntry(e1.get(2), "CB_LOAN", "waterfall:" + k1 + ":cb");
		assertEntry(e1.get(3), "WITHDRAWAL", "withdrawal:" + k1);
		assertThat(balance(a.fireSaleLoss())).isEqualTo(200);
		assertThat(balance(a.cbPenaltyExpense())).isEqualTo(22);
		assertSheet(bank, 0, 0, 0, 10000, 2222, 1778, 6000);
		assertThat(balance(c3)).isEqualTo(1000);
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.OPERATING);

		// W2: 4500 from #2 -> CB only
		String k2 = "a-w2-" + TreasuryFixtures.uniqueKey();
		assertThat(withdraw(c2, 4500, k2).status()).isEqualTo(WithdrawalStatus.SETTLED);
		List<Map<String, Object>> e2 = entriesOf(bank.bankId(), k2);
		assertThat(e2).hasSize(2);
		assertEntry(e2.get(0), "CB_LOAN", "waterfall:" + k2 + ":cb");
		assertEntry(e2.get(1), "WITHDRAWAL", "withdrawal:" + k2);
		assertThat(balance(a.cbPenaltyExpense())).isEqualTo(67);
		assertSheet(bank, 0, 0, 0, 10000, 6767, 1733, 1500);
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.OPERATING);

		// W3: 1000 from #3 -> plan cannot cover: ILLIQUID, nothing posted, 503 path
		String k3 = "a-w3-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult w3 = withdraw(c3, 1000, k3);
		assertThat(w3.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(w3.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
		assertThat(entriesOf(bank.bankId(), k3)).isEmpty();
		assertSheet(bank, 0, 0, 0, 10000, 6767, 1733, 1500);
		assertThat(balance(a.cbPenaltyExpense())).isEqualTo(67);
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.FAILED);
		LiquidityReport r = treasury.liquidity(bank.bankId());
		assertThat(r.failureReason()).isEqualTo(FailureReason.ILLIQUID);
		assertThat(r.survivalHorizonHours()).isZero();

		// W4: 100 from #1 -> BANK_FAILED, no entries
		String k4 = "a-w4-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult w4 = withdraw(c1, 100, k4);
		assertThat(w4.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(w4.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
		assertThat(entriesOf(bank.bankId(), k4)).isEmpty();
		assertSheet(bank, 0, 0, 0, 10000, 6767, 1733, 1500);
	}

	@Test
	void scenarioB_cbOff_endsInsolvent() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioB());
		long c1 = bank.depositAccountIds().get(0);
		long c2 = bank.depositAccountIds().get(1);
		BankAccountIds a = bank.accounts();

		String k1 = "b-w1-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult w1 = withdraw(c1, 9000, k1);
		assertThat(w1.status()).isEqualTo(WithdrawalStatus.SETTLED);
		List<Map<String, Object>> e1 = entriesOf(bank.bankId(), k1);
		assertThat(e1).hasSize(4);
		assertEntry(e1.get(0), "ASSET_SALE", "waterfall:" + k1 + ":l1");
		assertEntry(e1.get(1), "ASSET_SALE", "waterfall:" + k1 + ":l2a");
		assertEntry(e1.get(2), "FIRE_SALE", "waterfall:" + k1 + ":fire");
		assertEntry(e1.get(3), "WITHDRAWAL", "withdrawal:" + k1);
		assertThat(balance(a.fireSaleLoss())).isEqualTo(200 + 943);
		assertThat(balance(a.cbBorrowing())).isZero();
		assertSheet(bank, 0, 0, 0, 6857, 0, -643, 7500);
		assertThat(balance(c1)).isZero();
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.FAILED);
		LiquidityReport r = treasury.liquidity(bank.bankId());
		assertThat(r.failureReason()).isEqualTo(FailureReason.INSOLVENT);
		assertThat(r.equityMinor()).isEqualTo(-643);

		String k2 = "b-w2-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult w2 = withdraw(c2, 100, k2);
		assertThat(w2.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(w2.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
		assertThat(entriesOf(bank.bankId(), k2)).isEmpty();
		assertSheet(bank, 0, 0, 0, 6857, 0, -643, 7500);
	}

	@Test
	void scenarioE_l1Only() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioE());
		String k = "e-w1-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult w = withdraw(bank.depositAccountIds().get(0), 1500, k);
		assertThat(w.status()).isEqualTo(WithdrawalStatus.SETTLED);
		List<Map<String, Object>> e = entriesOf(bank.bankId(), k);
		assertThat(e).hasSize(2);
		assertEntry(e.get(0), "ASSET_SALE", "waterfall:" + k + ":l1");
		assertEntry(e.get(1), "WITHDRAWAL", "withdrawal:" + k);
		assertSheet(bank, 0, 1500, 0, 0, 0, 500, 1000);
		assertThat(treasury.status(bank.bankId())).isEqualTo(BankStatus.OPERATING);
	}

	@Test
	void replayOfAWaterfallWithdrawalDoesNotSellAgain() {
		CreatedBank bank = fixtures.newManagedBank(TreasuryFixtures.scenarioE());
		long customer = bank.depositAccountIds().get(0);
		String k = "e-replay-" + TreasuryFixtures.uniqueKey();
		WithdrawalResult first = withdraw(customer, 1500, k);
		WithdrawalResult second = withdraw(customer, 1500, k);
		assertThat(second.replayed()).isTrue();
		assertThat(second.withReplayed(false)).isEqualTo(first);
		assertThat(entriesOf(bank.bankId(), k)).hasSize(2);
		assertSheet(bank, 0, 1500, 0, 0, 0, 500, 1000);
	}
}
