package com.bankrun.simulation.internal.scenario;

import com.bankrun.simulation.ScenarioNotFoundException;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ScenarioService {

    private final ScenarioRepository scenarios;

    ScenarioService(ScenarioRepository scenarios) {
        this.scenarios = scenarios;
    }

    @Transactional
    public ScenarioRepository.Row create(String json) {
        ScenarioParams params = ScenarioJson.parse(json);
        long id = scenarios.insertCustom(params.name(), params.description(), ScenarioJson.canonicalJson(params),
                ScenarioJson.sha256(params));
        return get(id);
    }

    public ScenarioRepository.Row get(long id) {
        return scenarios.find(id).orElseThrow(() -> new ScenarioNotFoundException(id));
    }

    public List<ScenarioRepository.Row> list() {
        return scenarios.list();
    }
}
