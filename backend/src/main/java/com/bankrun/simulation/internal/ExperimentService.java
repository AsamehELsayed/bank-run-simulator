package com.bankrun.simulation.internal;

import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.simulation.ExperimentNotFoundException;
import com.bankrun.simulation.InvalidScenarioException;
import com.bankrun.simulation.SimulationBusyException;
import com.bankrun.simulation.internal.persistence.ExperimentRepository;
import com.bankrun.simulation.internal.persistence.ScenarioRepository;
import com.bankrun.simulation.internal.scenario.Rates;
import com.bankrun.simulation.internal.scenario.ScenarioJson;
import com.bankrun.simulation.internal.scenario.ScenarioParams;
import com.bankrun.simulation.internal.scenario.ScenarioService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Monte Carlo experiments: the survival probability of one scenario over a grid of deposit insurance cap x
 * contagion, several seeds per cell. Every cell uses the same seeds (common random numbers).
 */
@Service
public class ExperimentService {

    /** The request; null {@code baseSeed} or {@code durationHours} means "use the scenario's value". */
    public record StartExperiment(Long scenarioId, Integer seeds, Long baseSeed, Integer customers,
                                  Integer durationHours, List<Long> insuranceCapsMinor,
                                  List<String> contagionPerHour) {}

    /** {@code survivalProbability} and {@code uninsuredShare} are scale-6 strings, null until measured. */
    public record Cell(long capMinor, String contagionPerHour, int completed, int survived,
                       String survivalProbability, String uninsuredShare) {}

    public record View(long id, long scenarioId, String status, int totalRuns, int completedRuns, int seeds,
                       int customers, String currency, List<Long> insuranceCapsMinor, List<String> contagionPerHour,
                       List<Cell> cells) {}

    public record Started(View experiment, boolean replayed) {}

    /** What is stored in {@code experiment.spec}. */
    private record Spec(int seeds, long baseSeed, int customers, int durationHours, String currency,
                        List<Long> insuranceCapsMinor, List<String> contagionPerHour) {}

    private static final int MAX_VALUES = 6;
    private static final int MAX_SEEDS = 20;
    private static final int MAX_RUNS = 200;
    private static final int MIN_CUSTOMERS = 100;
    private static final int MAX_CUSTOMERS = 20_000;

    private final ScenarioService scenarios;
    private final ExperimentRepository experiments;
    private final ExperimentRunner runner;
    private final JsonMapper json = JsonMapper.builder().build();

    ExperimentService(ScenarioService scenarios, ExperimentRepository experiments, ExperimentRunner runner) {
        this.scenarios = scenarios;
        this.experiments = experiments;
        this.runner = runner;
    }

    public Started start(String idempotencyKey, StartExperiment request) {
        if (idempotencyKey.isEmpty() || idempotencyKey.length() > 255
                || !idempotencyKey.chars().allMatch(c -> c >= 0x21 && c <= 0x7E)) {
            throw new InvalidIdempotencyKeyException("must be 1..255 printable ASCII characters");
        }
        if (request.scenarioId() == null) {
            throw new InvalidScenarioException("scenarioId", "is required");
        }
        String requestSha = sha256(json.writeValueAsString(request));
        Optional<ExperimentRepository.Row> existing = experiments.findByKey(idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), idempotencyKey, requestSha);
        }

        ScenarioRepository.Row scenario = scenarios.get(request.scenarioId());
        ScenarioParams base = ScenarioJson.parse(scenario.params());
        int seeds = between("seeds", request.seeds(), 1, MAX_SEEDS);
        int customers = between("customers", request.customers(), MIN_CUSTOMERS, MAX_CUSTOMERS);
        List<Long> caps = values("insuranceCapsMinor", request.insuranceCapsMinor());
        List<BigDecimal> contagions = values("contagionPerHour",
                values("contagionPerHour", request.contagionPerHour()).stream().map(ExperimentService::rate)
                        .toList());
        int totalRuns = caps.size() * contagions.size() * seeds;
        if (totalRuns > MAX_RUNS) {
            throw new InvalidScenarioException("seeds", "the grid has " + totalRuns + " runs, at most " + MAX_RUNS);
        }
        long baseSeed = request.baseSeed() == null ? base.defaultSeed() : request.baseSeed();
        int hours = request.durationHours() == null ? base.durationHours() : request.durationHours();

        // built before the insert, so an invalid cell is a 400 and nothing is stored
        List<ExperimentRunner.Job> jobs = new ArrayList<>(totalRuns);
        for (BigDecimal contagion : contagions) {
            for (long cap : caps) {
                for (int k = 0; k < seeds; k++) {
                    jobs.add(job(base, cap, contagion, baseSeed + k, customers, hours));
                }
            }
        }

        Spec spec = new Spec(seeds, baseSeed, customers, hours, base.currency(), caps,
                contagions.stream().map(BigDecimal::toPlainString).toList());
        long id;
        try {
            id = experiments.insert(scenario.id(), idempotencyKey, requestSha, json.writeValueAsString(spec),
                    totalRuns);
        } catch (DuplicateKeyException e) {
            // either the same key raced us, or another experiment is running
            return experiments.findByKey(idempotencyKey)
                    .map(row -> replay(row, idempotencyKey, requestSha))
                    .orElseThrow(() -> new SimulationBusyException(1));
        }
        try {
            View view = view(id);
            runner.submit(id, scenario.id(), jobs);
            return new Started(view, false);
        } catch (RuntimeException e) {
            // nothing will run this row, and a RUNNING one blocks every later experiment
            experiments.finish(id, "ERROR");
            throw e;
        }
    }

    public View view(long id) {
        ExperimentRepository.Row row = experiments.find(id).orElseThrow(() -> new ExperimentNotFoundException(id));
        Spec spec = json.readValue(row.spec(), Spec.class);
        List<ExperimentRepository.CellTotals> totals = experiments.totals(id);
        List<Cell> cells = new ArrayList<>();
        int completedRuns = 0;
        for (String contagion : spec.contagionPerHour()) {
            for (long cap : spec.insuranceCapsMinor()) {
                ExperimentRepository.CellTotals t = totals.stream()
                        .filter(c -> c.capMinor() == cap
                                && c.contagionPerHour().compareTo(new BigDecimal(contagion)) == 0)
                        .findFirst().orElse(null);
                int completed = t == null ? 0 : t.completed();
                completedRuns += completed;
                cells.add(new Cell(cap, contagion, completed, t == null ? 0 : t.survived(),
                        completed == 0 ? null : ratio(BigDecimal.valueOf(t.survived()), BigDecimal.valueOf(completed)),
                        t == null || t.depositsMinor() == null ? null
                                : ratio(t.uninsuredMinor(), t.depositsMinor())));
            }
        }
        return new View(row.id(), row.scenarioId(), row.status(), row.totalRuns(), completedRuns, spec.seeds(),
                spec.customers(), spec.currency(), spec.insuranceCapsMinor(), spec.contagionPerHour(), cells);
    }

    private Started replay(ExperimentRepository.Row row, String key, String requestSha) {
        if (!row.requestSha256().equals(requestSha)) {
            throw new IdempotencyKeyReusedException(key);
        }
        return new Started(view(row.id()), true);
    }

    private static ExperimentRunner.Job job(ScenarioParams base, long cap, BigDecimal contagion, long seed,
                                            int customers, int hours) {
        ScenarioParams.Policy p = base.policy();
        ScenarioParams.Behaviour b = base.behaviour();
        ScenarioParams cell = new ScenarioParams(base.schemaVersion(), base.code(), base.name(), base.description(),
                seed, customers, hours, base.tickMinutes(), base.currency(), base.balanceSheet(),
                new ScenarioParams.Behaviour(b.baseRatePerHour(), b.shocks(), contagion, b.contagionWindowHours(),
                        b.uninsuredPenaltyPerHour(), b.segmentMultiplier(), b.withdrawFraction()),
                new ScenarioParams.Policy(cap, p.centralBankFacility(), p.withdrawalLimitPerDayMinor(),
                        p.withdrawalGate(), p.depositRateRaise()));
        ScenarioParams valid = ScenarioJson.applyOverrides(cell, null, null, null, null);
        return new ExperimentRunner.Job(cap, contagion, seed, customers, hours * 3600L, valid.tickMinutes() * 60,
                ScenarioJson.canonicalJson(valid), ScenarioJson.sha256(valid), base.currency());
    }

    private static int between(String field, Integer value, int min, int max) {
        if (value == null || value < min || value > max) {
            throw new InvalidScenarioException(field, "must be between " + min + " and " + max);
        }
        return value;
    }

    private static <T> List<T> values(String field, List<T> values) {
        if (values == null || values.isEmpty() || values.size() > MAX_VALUES
                || values.stream().anyMatch(Objects::isNull) || values.stream().distinct().count() != values.size()) {
            throw new InvalidScenarioException(field, "must have 1 to " + MAX_VALUES + " distinct values");
        }
        return values;
    }

    private static BigDecimal rate(String value) {
        try {
            return Rates.rate(value);
        } catch (IllegalArgumentException e) {
            throw new InvalidScenarioException("contagionPerHour", e.getMessage());
        }
    }

    private static String ratio(BigDecimal part, BigDecimal whole) {
        return part.divide(whole, Rates.SCALE, RoundingMode.FLOOR).toPlainString();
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
