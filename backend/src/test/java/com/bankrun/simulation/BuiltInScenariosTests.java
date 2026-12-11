package com.bankrun.simulation;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.TestcontainersConfiguration;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.scenario.BuiltInScenarios;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class BuiltInScenariosTests {

	@Autowired
	private BuiltInScenarios builtIns;
	@Autowired
	private ScenarioRepository scenarios;

	@Test
	void startupInsertsTheFourScenariosOnce() {
		builtIns.load();

		assertThat(scenarios.list()).filteredOn(ScenarioRepository.Row::builtIn)
				.extracting(ScenarioRepository.Row::code)
				.containsExactly("CALM", "DIGITAL_RUN", "RUMOR", "SVB_LIKE");
	}
}
