package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import com.bankrun.simulation.internal.scenario.ScenarioParams.CentralBankFacility;
import com.bankrun.simulation.internal.scenario.ScenarioParams.DepositRateRaise;
import com.bankrun.simulation.internal.scenario.ScenarioParams.Policy;
import com.bankrun.simulation.internal.scenario.ScenarioParams.WithdrawalGate;
import java.math.BigDecimal;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

/** Each policy lever against the same SVB-like run (20,000 customers, seed 1). */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@RecordApplicationEvents
class PolicyLeverTests {

	@Autowired
	private RunEngine engine;
	@Autowired
	private ScenarioRepository scenarios;
	@Autowired
	private SimRunRepository runRows;
	@Autowired
	private SimulationRuns runs;
	@Autowired
	private ApplicationEvents events;

	private record Result(RunView run, List<RunSnapshotTaken> snapshots) {

		BigDecimal outflow24() {
			return snapshots.stream().filter(s -> s.simTime() <= 86_400L).reduce((a, b) -> b)
					.map(s -> new BigDecimal(s.outflowShare())).orElseThrow();
		}

		long failedAtOrNever() {
			return run.failedAtSimTime() == null ? Long.MAX_VALUE : run.failedAtSimTime();
		}
	}

	private Result run(UnaryOperator<Policy> lever) {
		long id = SimulationFixtures.queue(scenarios, runRows, "SVB_LIKE", 1L, 20_000, 48, lever);
		engine.execute(id);
		RunView view = runs.find(id).orElseThrow();
		assertThat(view.status()).isEqualTo(RunStatus.COMPLETED);
		return new Result(view, events.stream(RunSnapshotTaken.class).filter(s -> s.runId() == id).toList());
	}

	@Test
	void everyLeverMovesTheOutcomeTheExpectedWay() {
		Result base = run(p -> p);
		Result centralBank = run(p -> new Policy(p.depositInsuranceCapMinor(),
				new CentralBankFacility(true, p.centralBankFacility().penaltyRate(), null),
				p.withdrawalLimitPerDayMinor(), p.withdrawalGate(), p.depositRateRaise()));
		Result dailyLimit = run(p -> new Policy(p.depositInsuranceCapMinor(), p.centralBankFacility(), 500_000L,
				p.withdrawalGate(), p.depositRateRaise()));
		Result rateRaise = run(p -> new Policy(p.depositInsuranceCapMinor(), p.centralBankFacility(),
				p.withdrawalLimitPerDayMinor(), p.withdrawalGate(),
				new DepositRateRaise(0, 1000, p.depositRateRaise().reliefPerHourPerBp())));
		Result noInsurance = run(p -> new Policy(0L, p.centralBankFacility(), p.withdrawalLimitPerDayMinor(),
				p.withdrawalGate(), p.depositRateRaise()));
		Result gate = run(p -> new Policy(p.depositInsuranceCapMinor(), p.centralBankFacility(),
				p.withdrawalLimitPerDayMinor(), new WithdrawalGate(6, null, null), p.depositRateRaise()));

		assertThat(centralBank.failedAtOrNever()).isGreaterThan(base.failedAtOrNever());
		assertThat(dailyLimit.outflow24()).isLessThan(base.outflow24());
		assertThat(rateRaise.outflow24()).isLessThan(base.outflow24());
		assertThat(noInsurance.outflow24()).isGreaterThan(base.outflow24());
		// closed at hour 6 and never reopened: nothing settles after it
		assertThat(gate.snapshots()).filteredOn(s -> s.simTime() > 7 * 3600L)
				.isNotEmpty()
				.allMatch(s -> s.gateClosed() && s.outflowMinorSinceLast() == 0 && s.queueLen() > 0);
		assertThat(gate.run().outcome()).isEqualTo(RunOutcome.SURVIVED);
	}
}
