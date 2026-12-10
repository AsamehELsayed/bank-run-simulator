package com.bankrun.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.common.Money;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Withdrawal path against a scriptable fake {@link LiquidityPort} (M2 plan D1/D2/D7). The fake is {@code @Primary}
 * and imported only by this class, so its Spring context is never shared with other tests.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, WithdrawalLiquidityPortTests.FakePortConfig.class})
class WithdrawalLiquidityPortTests {

	enum Raise { REFILL, REFILL_TOO_LITTLE, BANK_FAILED, UNSUPPORTED }

	record RaiseCall(long bankId, Money shortfall, String prefix, String createdBy) {}

	/** Scriptable per bank; an unconfigured bank behaves as unmanaged (empty lock set, never failed, UNSUPPORTED). */
	static class ScriptableLiquidityPort implements LiquidityPort {

		final Map<Long, Set<Long>> lockSets = new ConcurrentHashMap<>();
		final Set<Long> failed = ConcurrentHashMap.newKeySet();
		final Map<Long, Raise> raiseMode = new ConcurrentHashMap<>();
		final Map<Long, Long> equityOf = new ConcurrentHashMap<>();
		final List<Long> lockSetRequests = new CopyOnWriteArrayList<>();
		final List<RaiseCall> raiseCalls = new CopyOnWriteArrayList<>();
		private final LedgerService ledger;

		ScriptableLiquidityPort(LedgerService ledger) {
			this.ledger = ledger;
		}

		@Override
		public Set<Long> withdrawalLockSet(long bankId) {
			lockSetRequests.add(bankId);
			return lockSets.getOrDefault(bankId, Set.of());
		}

		@Override
		public boolean isFailed(long bankId) {
			return failed.contains(bankId);
		}

		@Override
		public LiquidityResult raiseCash(long bankId, Money shortfall, String prefix, String createdBy) {
			raiseCalls.add(new RaiseCall(bankId, shortfall, prefix, createdBy));
			Raise mode = raiseMode.getOrDefault(bankId, Raise.UNSUPPORTED);
			switch (mode) {
				case UNSUPPORTED:
					return LiquidityResult.UNSUPPORTED;
				case BANK_FAILED:
					failed.add(bankId);
					return LiquidityResult.BANK_FAILED;
				default:
					Money refill = mode == Raise.REFILL ? shortfall : Money.of(shortfall.amountMinor() - 1,
							shortfall.currencyCode());
					long reserve = ledgerReserve(bankId);
					ledger.post(NewEntry.of(bankId, EntryKind.CAPITAL, prefix + ":refill", createdBy,
							new NewPosting(reserve, refill),
							new NewPosting(equityOf.get(bankId), refill.negate())));
					return LiquidityResult.RAISED;
			}
		}

		private final Map<Long, Long> reserveOf = new ConcurrentHashMap<>();

		long ledgerReserve(long bankId) {
			return reserveOf.get(bankId);
		}
	}

	@TestConfiguration(proxyBeanMethods = false)
	static class FakePortConfig {
		@Bean
		@Primary
		ScriptableLiquidityPort scriptableLiquidityPort(LedgerService ledger) {
			return new ScriptableLiquidityPort(ledger);
		}
	}

	@Autowired
	private WithdrawalService withdrawals;
	@Autowired
	private LedgerService ledger;
	@Autowired
	private AccountService accounts;
	@Autowired
	private JdbcTemplate jdbc;
	@Autowired
	private ScriptableLiquidityPort port;

	private LedgerFixtures fixtures;

	@BeforeEach
	void setUp() {
		fixtures = new LedgerFixtures(accounts);
	}

	private static Money egp(long minor) {
		return Money.of(minor, "EGP");
	}

	private static WithdrawalCommand cmd(long account, long minor, String key) {
		return new WithdrawalCommand(account, egp(minor), key, "tester");
	}

	private long balance(long accountId) {
		return ledger.balanceOf(accountId).balance().amountMinor();
	}

	private long entries(long bankId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE bank_id = ? AND kind = 'WITHDRAWAL'",
				Long.class, bankId);
	}

	private long requestRows(long accountId) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM withdrawal_request WHERE account_id = ?", Long.class,
				accountId);
	}

	private BankAccounts managedBank(long capital, Raise mode) {
		BankAccounts bank = fixtures.newBank(capital, "EGP");
		port.equityOf.put(bank.bankId(), bank.equityAccountId());
		port.reserveOf.put(bank.bankId(), bank.cashReserveAccountId());
		port.raiseMode.put(bank.bankId(), mode);
		return bank;
	}

	private void drainReserve(BankAccounts bank) {
		long reserve = balance(bank.cashReserveAccountId());
		ledger.post(NewEntry.of(bank.bankId(), EntryKind.CAPITAL, "drain-" + LedgerFixtures.uniqueKey(), "tester",
				new NewPosting(bank.equityAccountId(), egp(reserve)),
				new NewPosting(bank.cashReserveAccountId(), egp(-reserve))));
	}

	@Test
	void lockSetFromPortIsLockedTogetherWithCustomerAndReserve() {
		BankAccounts bank = managedBank(10_000, Raise.UNSUPPORTED);
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		port.lockSets.put(bank.bankId(), Set.of(bank.equityAccountId()));

		WithdrawalResult r = withdrawals.withdraw(cmd(customer, 100, LedgerFixtures.uniqueKey()));

		assertThat(r.status()).isEqualTo(WithdrawalStatus.SETTLED);
		assertThat(port.lockSetRequests).contains(bank.bankId());
	}

	@Test
	void unknownAccountInPortLockSetProvesItWasPassedToTheLockStatement() {
		BankAccounts bank = managedBank(10_000, Raise.UNSUPPORTED);
		long customer = fixtures.newFundedCustomer(bank, 5_000);
		port.lockSets.put(bank.bankId(), Set.of(Long.MAX_VALUE - 7));
		String key = LedgerFixtures.uniqueKey();

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(customer, 100, key)))
				.isInstanceOf(AccountNotFoundException.class);

		assertThat(requestRows(customer)).isZero();
		assertThat(balance(customer)).isEqualTo(5_000);
	}

	@Test
	void unconfiguredBankBehavesAsUnmanaged() {
		BankAccounts bank = fixtures.newBank(1, "EGP");
		long customer = fixtures.newFundedCustomer(bank, 5_000); // reserve 5001 after the deposit

		WithdrawalResult r = withdrawals.withdraw(cmd(customer, 5_000, LedgerFixtures.uniqueKey()));

		assertThat(r.status()).isEqualTo(WithdrawalStatus.SETTLED);
		assertThat(port.raiseCalls).noneMatch(c -> c.bankId() == bank.bankId());
	}

	@Test
	void failedBankBeatsInsufficientFundsAndReplayIsIdentical() {
		BankAccounts bank = managedBank(10_000, Raise.REFILL);
		long customer = fixtures.newFundedCustomer(bank, 100);
		port.failed.add(bank.bankId());
		String key = LedgerFixtures.uniqueKey();

		WithdrawalResult first = withdrawals.withdraw(cmd(customer, 500, key)); // 500 > 100: would be INSUFFICIENT_FUNDS
		WithdrawalResult replay = withdrawals.withdraw(cmd(customer, 500, key));

		assertThat(first.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(first.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
		assertThat(first.replayed()).isFalse();
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.withReplayed(false)).isEqualTo(first);
		assertThat(requestRows(customer)).isEqualTo(1);
		assertThat(entries(bank.bankId())).isZero();
		assertThat(balance(customer)).isEqualTo(100);
		assertThat(port.raiseCalls).noneMatch(c -> c.bankId() == bank.bankId());
	}

	@Test
	void shortfallIsRaisedThroughThePortAndThenSettles() {
		BankAccounts bank = managedBank(1, Raise.REFILL);
		long customer = fixtures.newFundedCustomer(bank, 1_000); // reserve 1000
		// move 1000 out of the reserve with a raw entry so the customer still has funds but the reserve is empty
		drainReserve(bank);
		assertThat(balance(bank.cashReserveAccountId())).isZero();
		String key = LedgerFixtures.uniqueKey();

		WithdrawalResult r = withdrawals.withdraw(cmd(customer, 400, key));

		assertThat(r.status()).isEqualTo(WithdrawalStatus.SETTLED);
		assertThat(r.balanceAfter()).isEqualTo(egp(600));
		assertThat(port.raiseCalls).filteredOn(c -> c.bankId() == bank.bankId()).hasSize(1);
		RaiseCall call = port.raiseCalls.stream().filter(c -> c.bankId() == bank.bankId()).findFirst().orElseThrow();
		assertThat(call.bankId()).isEqualTo(bank.bankId());
		assertThat(call.shortfall()).isEqualTo(egp(400));
		assertThat(call.prefix()).isEqualTo("waterfall:" + key);
		assertThat(call.createdBy()).isEqualTo("tester");
		assertThat(balance(bank.cashReserveAccountId())).isZero(); // 0 + 400 raised - 400 paid
		assertThat(entries(bank.bankId())).isEqualTo(1);
		assertThat(ledger.reconcile(bank.bankId()).clean()).isTrue();
	}

	@Test
	void portReportingBankFailedPersistsRejectionAndReplaysIt() {
		BankAccounts bank = managedBank(1, Raise.BANK_FAILED);
		long customer = fixtures.newFundedCustomer(bank, 1_000);
		drainReserve(bank);
		String key = LedgerFixtures.uniqueKey();

		WithdrawalResult first = withdrawals.withdraw(cmd(customer, 400, key));
		WithdrawalResult replay = withdrawals.withdraw(cmd(customer, 400, key));

		assertThat(first.status()).isEqualTo(WithdrawalStatus.REJECTED);
		assertThat(first.rejectReason()).isEqualTo(RejectReason.BANK_FAILED);
		assertThat(first.journalEntryId()).isNull();
		assertThat(replay.replayed()).isTrue();
		assertThat(replay.withReplayed(false)).isEqualTo(first);
		assertThat(port.raiseCalls).filteredOn(c -> c.bankId() == bank.bankId()).hasSize(1); // the replay never reaches the port
		assertThat(entries(bank.bankId())).isZero();
		assertThat(balance(customer)).isEqualTo(1_000);
	}

	@Test
	void unsupportedKeepsM1InsufficientLiquidityAndPersistsNothing() {
		BankAccounts bank = managedBank(1, Raise.UNSUPPORTED);
		long customer = fixtures.newFundedCustomer(bank, 1_000);
		drainReserve(bank);
		String key = LedgerFixtures.uniqueKey();

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(customer, 400, key)))
				.isInstanceOf(InsufficientLiquidityException.class);

		assertThat(requestRows(customer)).isZero();
		assertThat(entries(bank.bankId())).isZero();
		assertThat(balance(customer)).isEqualTo(1_000);
	}

	@Test
	void portClaimingRaisedWithoutEnoughCashRollsBackEverything() {
		BankAccounts bank = managedBank(1, Raise.REFILL_TOO_LITTLE);
		long customer = fixtures.newFundedCustomer(bank, 1_000);
		drainReserve(bank);
		String key = LedgerFixtures.uniqueKey();

		assertThatThrownBy(() -> withdrawals.withdraw(cmd(customer, 400, key)))
				.isInstanceOf(IllegalStateException.class);

		assertThat(requestRows(customer)).isZero();
		assertThat(entries(bank.bankId())).isZero();
		assertThat(balance(bank.cashReserveAccountId())).isZero(); // the partial refill rolled back
		assertThat(balance(customer)).isEqualTo(1_000);
	}
}
