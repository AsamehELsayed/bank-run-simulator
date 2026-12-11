package com.bankrun.simulation.internal;

import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.simulation.InvalidScenarioException;
import com.bankrun.simulation.SimulationBusyException;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.persistence.SimRunRepository;
import com.bankrun.simulation.internal.persistence.SimRunRow;
import com.bankrun.simulation.internal.scenario.ScenarioJson;
import com.bankrun.simulation.internal.scenario.ScenarioParams;
import com.bankrun.simulation.internal.scenario.ScenarioService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Idempotent run start (M3 plan D13). Not {@code @Transactional}: the single insert commits on its own, so the
 * engine thread sees the row and a duplicate key can be looked up in a fresh statement.
 */
@Service
public class RunService {

    /** The request values; null means "use the scenario's value". */
    public record StartRun(Long seed, Integer customers, Integer durationHours, String policyJson) {}

    public record Started(SimRunRow run, boolean replayed) {}

    private final ScenarioService scenarios;
    private final SimRunRepository runs;
    private final RunExecutor executor;
    private final int maxPending;
    private final int maxCustomers;

    RunService(ScenarioService scenarios, SimRunRepository runs, RunExecutor executor,
               @Value("${bankrun.simulation.max-pending:20}") int maxPending,
               @Value("${bankrun.simulation.max-customers:1000000}") int maxCustomers) {
        this.scenarios = scenarios;
        this.runs = runs;
        this.executor = executor;
        this.maxPending = maxPending;
        this.maxCustomers = maxCustomers;
    }

    public Started start(long scenarioId, String idempotencyKey, StartRun request) {
        validate(idempotencyKey);
        ScenarioRepository.Row scenario = scenarios.get(scenarioId);
        ScenarioParams base = ScenarioJson.parse(scenario.params());
        ScenarioParams.Policy policy = request.policyJson() == null ? null
                : ScenarioJson.parsePolicy(request.policyJson());
        String requestSha = sha256(scenarioId + "|" + request.seed() + "|" + request.customers() + "|"
                + request.durationHours() + "|" + (policy == null ? "-" : ScenarioJson.canonicalJson(
                        ScenarioJson.applyOverrides(base, null, null, null, policy))));

        Optional<SimRunRow> existing = runs.findByKey(idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), idempotencyKey, requestSha);
        }
        ScenarioParams effective = ScenarioJson.applyOverrides(base, request.seed(), request.customers(),
                request.durationHours(), policy);
        if (effective.customers() > maxCustomers) {
            throw new InvalidScenarioException("customers", "must be at most " + maxCustomers);
        }
        if (runs.countPending() >= maxPending) {
            throw new SimulationBusyException(maxPending);
        }
        long runId;
        try {
            runId = runs.insertQueued(scenarioId, idempotencyKey, requestSha, effective.defaultSeed(),
                    effective.customers(), effective.durationHours() * 3600L, effective.tickMinutes() * 60,
                    ScenarioJson.canonicalJson(effective), ScenarioJson.sha256(effective));
        } catch (DuplicateKeyException e) {
            return replay(runs.findByKey(idempotencyKey).orElseThrow(() -> e), idempotencyKey, requestSha);
        }
        SimRunRow row = runs.find(runId).orElseThrow();
        executor.submit(runId);
        return new Started(row, false);
    }

    private static Started replay(SimRunRow row, String key, String requestSha) {
        if (!row.requestSha256().equals(requestSha)) {
            throw new IdempotencyKeyReusedException(key);
        }
        return new Started(row, true);
    }

    private static void validate(String key) {
        if (key.isEmpty() || key.length() > 255 || !key.chars().allMatch(c -> c >= 0x21 && c <= 0x7E)) {
            throw new InvalidIdempotencyKeyException("must be 1..255 printable ASCII characters");
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
