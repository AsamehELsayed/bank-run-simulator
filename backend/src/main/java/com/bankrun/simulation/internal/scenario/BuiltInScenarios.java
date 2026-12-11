package com.bankrun.simulation.internal.scenario;

import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** Inserts the shipped scenarios at startup; a changed file becomes a new row, old runs keep theirs. */
@Component
public class BuiltInScenarios {

    static final List<String> FILES = List.of("calm", "rumor", "svb-like", "digital-run");

    private final ScenarioRepository scenarios;

    BuiltInScenarios(ScenarioRepository scenarios) {
        this.scenarios = scenarios;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void load() {
        for (String file : FILES) {
            ScenarioParams params = ScenarioJson.parse(read(file));
            scenarios.insertBuiltInIfAbsent(params.code(), params.name(), params.description(),
                    ScenarioJson.canonicalJson(params), ScenarioJson.sha256(params));
        }
    }

    private static String read(String file) {
        try {
            return new ClassPathResource("scenarios/" + file + ".json").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
