package com.bankrun.treasury;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.ledger.BatchLedgerService;
import com.bankrun.ledger.BatchOutcome;
import com.bankrun.ledger.BatchWithdrawalResult;
import com.bankrun.ledger.LiquidityPort;
import com.bankrun.ledger.WithdrawalBatch;
import java.util.Currency;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** The withdrawal gate lever at service level: persisted, reported by the port, enforced by batch settlement. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class WithdrawalGateLeverTests {

	@Autowired
	private TreasuryService treasury;
	@Autowired
	private BatchLedgerService batches;
	@Autowired
	private LiquidityPort port;
	@Autowired
	private TransactionTemplate tx;
	@Autowired
	private JdbcTemplate jdbc;

	private boolean storedGate(long bankId) {
		return jdbc.queryForObject("SELECT withdrawal_gate_closed FROM bank_treasury WHERE bank_id = ?",
				Boolean.class, bankId);
	}

	private boolean portGate(long bankId) {
		return tx.execute(s -> port.isWithdrawalGateClosed(bankId));
	}

	private BatchWithdrawalResult settle(CreatedBank bank, long amount) {
		return tx.execute(s -> batches.settleWithdrawals(new WithdrawalBatch(bank.bankId(), Currency.getInstance("EGP"),
				new long[] {bank.depositAccountIds().get(2)}, new long[] {amount},
				"sim:" + UUID.randomUUID() + ":", "sim", 1L, 300L)));
	}

	private long entries(long bankId) {
		return jdbc.queryForObject("SELECT count(*) FROM journal_entry WHERE bank_id = ?", Long.class, bankId);
	}

	@Test
	void aNewBankHasAnOpenGate() {
		CreatedBank bank = treasury.createBank(TreasuryFixtures.scenarioA());

		assertThat(storedGate(bank.bankId())).isFalse();
		assertThat(portGate(bank.bankId())).isFalse();
	}

	@Test
	void closedGateRejectsTheBatchAndReopeningSettlesIt() {
		CreatedBank bank = treasury.createBank(TreasuryFixtures.scenarioA());
		long before = entries(bank.bankId());

		treasury.setWithdrawalGate(bank.bankId(), true);

		assertThat(storedGate(bank.bankId())).isTrue();
		assertThat(portGate(bank.bankId())).isTrue();
		BatchWithdrawalResult rejected = settle(bank, 9000);
		assertThat(rejected.outcomes()).containsExactly(BatchOutcome.REJECTED_GATE_CLOSED);
		assertThat(rejected.balancesAfter()).containsExactly(10_000L);
		assertThat(rejected.waterfallCalls()).isZero();
		assertThat(rejected.bankFailed()).isFalse();
		assertThat(entries(bank.bankId())).isEqualTo(before);

		treasury.setWithdrawalGate(bank.bankId(), false);

		assertThat(storedGate(bank.bankId())).isFalse();
		assertThat(settle(bank, 9000).outcomes()).containsExactly(BatchOutcome.SETTLED);
	}

	@Test
	void aFailedBankReportsFailureEvenWithTheGateClosed() {
		CreatedBank bank = treasury.createBank(TreasuryFixtures.command("fails " + UUID.randomUUID(), 100, 0, 0, 10_000,
				java.util.List.of(1L, 1L, 9_000L), 0, false));
		assertThat(settle(bank, 9000).bankFailed()).isTrue();

		treasury.setWithdrawalGate(bank.bankId(), true);

		assertThat(settle(bank, 1).outcomes()).containsExactly(BatchOutcome.REJECTED_BANK_FAILED);
	}

	@Test
	void unknownBankIsRejected() {
		assertThatThrownBy(() -> treasury.setWithdrawalGate(Long.MAX_VALUE, true))
				.isInstanceOf(BankNotFoundException.class);
		assertThat(portGate(Long.MAX_VALUE)).isFalse();
	}
}
