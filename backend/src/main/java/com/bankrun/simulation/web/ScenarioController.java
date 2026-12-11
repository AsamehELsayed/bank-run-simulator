package com.bankrun.simulation.web;

import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.scenario.ScenarioJson;
import com.bankrun.simulation.internal.scenario.ScenarioService;
import java.net.URI;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/scenarios")
class ScenarioController {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ScenarioService scenarios;

    ScenarioController(ScenarioService scenarios) {
        this.scenarios = scenarios;
    }

    @GetMapping
    List<ScenarioResponseBody> list() {
        return scenarios.list().stream().map(ScenarioController::body).toList();
    }

    @GetMapping("/{id}")
    ScenarioResponseBody get(@PathVariable long id) {
        return body(scenarios.get(id));
    }

    /** The raw string goes to the strict scenario parser, not to the lenient MVC binding. */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ScenarioResponseBody> create(@RequestBody String json) {
        ScenarioRepository.Row row = scenarios.create(json);
        return ResponseEntity.created(URI.create("/api/scenarios/" + row.id())).body(body(row));
    }

    private static ScenarioResponseBody body(ScenarioRepository.Row row) {
        // JSONB does not keep key order, so the stored text is normalised again before it is served
        return new ScenarioResponseBody(row.id(), row.code(), row.name(), row.description(), row.builtIn(),
                row.paramsSha256(), JSON.readTree(ScenarioJson.normalize(row.params())));
    }
}
