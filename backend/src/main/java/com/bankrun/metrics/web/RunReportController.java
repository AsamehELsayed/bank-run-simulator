package com.bankrun.metrics.web;

import com.bankrun.metrics.internal.RunReport;
import com.bankrun.metrics.internal.RunReportService;
import com.bankrun.simulation.RunNotFoundException;
import com.bankrun.simulation.RunView;
import com.bankrun.simulation.SimulationRuns;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RunReportController {

    private final SimulationRuns runs;
    private final RunReportService reports;

    RunReportController(SimulationRuns runs, RunReportService reports) {
        this.runs = runs;
        this.reports = reports;
    }

    @GetMapping("/api/runs/{runId}/report")
    ResponseEntity<Object> report(@PathVariable long runId) {
        RunView run = runs.find(runId).orElseThrow(() -> new RunNotFoundException(runId));
        RunReport report = reports.report(run).orElse(null);
        if (report != null) {
            return ResponseEntity.ok(report);
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The run has not finished yet.");
        problem.setType(URI.create("urn:bankrun:problem:run-not-finished"));
        return ResponseEntity.status(HttpStatus.CONFLICT).body(problem);
    }
}
