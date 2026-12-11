package com.bankrun.simulation;

import com.bankrun.simulation.internal.engine.RunEngine;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import com.bankrun.simulation.internal.scenario.ScenarioJson;
import com.bankrun.simulation.internal.scenario.ScenarioParams;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** Queues a run of a built-in scenario and executes it on the calling thread. */
final class SimulationFixtures {

	private SimulationFixtures() {
	}

	static long queue(ScenarioRepository scenarios, SimRunRepository runs, String code, long seed, int customers,
			int hours) {
		return queue(scenarios, runs, code, seed, customers, hours, p -> p);
	}

	static long queue(ScenarioRepository scenarios, SimRunRepository runs, String code, long seed, int customers,
			int hours, UnaryOperator<ScenarioParams.Policy> lever) {
		ScenarioRepository.Row scenario = scenarios.list().stream()
				.filter(r -> code.equals(r.code())).findFirst().orElseThrow();
		ScenarioParams params = ScenarioJson.applyOverrides(ScenarioJson.parse(scenario.params()), seed, customers,
				hours, null);
		params = ScenarioJson.applyOverrides(params, null, null, null, lever.apply(params.policy()));
		String sha = ScenarioJson.sha256(params);
		return runs.insertQueued(scenario.id(), UUID.randomUUID().toString(), sha, seed, customers,
				hours * 3600L, params.tickMinutes() * 60, ScenarioJson.canonicalJson(params), sha);
	}

	static long run(RunEngine engine, ScenarioRepository scenarios, SimRunRepository runs, String code, long seed,
			int customers, int hours) {
		long runId = queue(scenarios, runs, code, seed, customers, hours);
		engine.execute(runId);
		return runId;
	}
}
