package com.bankrun;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

class ModularityTests {

	static final ApplicationModules modules = ApplicationModules.of(BankrunApplication.class);

	@Test
	void verifiesModuleStructure() {
		modules.verify();
	}

	@Test
	void allExpectedModulesAreDetected() {
		for (String name : List.of("ledger", "treasury", "simulation", "metrics", "common")) {
			assertThat(modules.getModuleByName(name)).as("module %s", name).isPresent();
		}
	}

	@Test
	void commonModuleIsOpen() {
		assertThat(modules.getModuleByName("common")).get().extracting(m -> m.isOpen()).isEqualTo(true);
	}

	@Test
	void writesModuleDocumentation() throws IOException {
		new Documenter(modules).writeModulesAsPlantUml().writeIndividualModulesAsPlantUml();
		try (Stream<Path> files = Files.list(Path.of("target", "spring-modulith-docs"))) {
			assertThat(files.filter(p -> p.toString().endsWith(".puml"))).isNotEmpty();
		}
	}
}
