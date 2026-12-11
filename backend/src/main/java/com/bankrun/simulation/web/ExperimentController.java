package com.bankrun.simulation.web;

import com.bankrun.simulation.internal.ExperimentService;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/experiments")
class ExperimentController {

    private final ExperimentService experiments;

    ExperimentController(ExperimentService experiments) {
        this.experiments = experiments;
    }

    @PostMapping
    ResponseEntity<ExperimentService.View> start(@RequestHeader("Idempotency-Key") String key,
                                                 @RequestBody ExperimentService.StartExperiment body) {
        ExperimentService.Started started = experiments.start(key, body);
        ResponseEntity.BodyBuilder builder = started.replayed()
                ? ResponseEntity.ok().header("Idempotent-Replayed", "true")
                : ResponseEntity.accepted();
        return builder.location(URI.create("/api/experiments/" + started.experiment().id()))
                .body(started.experiment());
    }

    @GetMapping("/{id}")
    ExperimentService.View view(@PathVariable long id) {
        return experiments.view(id);
    }
}
