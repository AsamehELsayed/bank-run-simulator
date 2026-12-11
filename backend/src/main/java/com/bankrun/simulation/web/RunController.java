package com.bankrun.simulation.web;

import com.bankrun.simulation.RunNotFoundException;
import com.bankrun.simulation.RunView;
import com.bankrun.simulation.SimulationRuns;
import com.bankrun.simulation.internal.RunService;
import com.bankrun.simulation.internal.persistence.SimRunRow;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RunController {

    private final RunService runService;
    private final SimulationRuns runs;

    RunController(RunService runService, SimulationRuns runs) {
        this.runService = runService;
        this.runs = runs;
    }

    @PostMapping("/api/scenarios/{id}/runs")
    ResponseEntity<StartRunResponseBody> start(@PathVariable long id,
                                               @RequestHeader("Idempotency-Key") String key,
                                               @RequestBody(required = false) StartRunRequestBody body) {
        RunService.StartRun request = body == null ? new RunService.StartRun(null, null, null, null)
                : new RunService.StartRun(body.seed(), body.customers(), body.durationHours(),
                        body.policy() == null || body.policy().isNull() ? null : body.policy().toString());
        RunService.Started started = runService.start(id, key, request);
        SimRunRow run = started.run();
        String statusUrl = "/api/runs/" + run.id();
        StartRunResponseBody response = new StartRunResponseBody(run.id(), run.scenarioId(), run.seed(),
                run.customerCount(), run.durationSimSeconds() / 3600, statusUrl, statusUrl + "/stream",
                statusUrl + "/report");
        ResponseEntity.BodyBuilder builder = started.replayed()
                ? ResponseEntity.ok().header("Idempotent-Replayed", "true")
                : ResponseEntity.accepted();
        return builder.location(URI.create(statusUrl)).body(response);
    }

    @GetMapping("/api/runs/{runId}")
    RunView status(@PathVariable long runId) {
        return runs.find(runId).orElseThrow(() -> new RunNotFoundException(runId));
    }
}
