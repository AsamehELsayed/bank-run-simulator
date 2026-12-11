package com.bankrun.simulation.web;

import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.simulation.ExperimentNotFoundException;
import com.bankrun.simulation.GenerationBankFailedException;
import com.bankrun.simulation.InvalidScenarioException;
import com.bankrun.simulation.RunNotFoundException;
import com.bankrun.simulation.ScenarioNotFoundException;
import com.bankrun.simulation.SimulationBusyException;
import com.bankrun.treasury.BankNotFoundException;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** RFC 9457 mapping for the simulation endpoints (M3 plan, task M3.5). */
@RestControllerAdvice(basePackageClasses = ScenarioController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class SimulationProblemHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(SimulationProblemHandler.class);

    private static final String TYPE_PREFIX = "urn:bankrun:problem:";

    @ExceptionHandler(InvalidScenarioException.class)
    ResponseEntity<ProblemDetail> handleInvalidScenario(InvalidScenarioException e) {
        return response(HttpStatus.BAD_REQUEST, "invalid-scenario", e.getMessage(), new HttpHeaders());
    }

    @ExceptionHandler(ScenarioNotFoundException.class)
    ResponseEntity<ProblemDetail> handleScenarioNotFound(ScenarioNotFoundException e) {
        return response(HttpStatus.NOT_FOUND, "scenario-not-found", "No scenario exists with the given id.", new HttpHeaders());
    }

    @ExceptionHandler(ExperimentNotFoundException.class)
    ResponseEntity<ProblemDetail> handleExperimentNotFound(ExperimentNotFoundException e) {
        return response(HttpStatus.NOT_FOUND, "experiment-not-found", "No experiment exists with the given id.", new HttpHeaders());
    }

    @ExceptionHandler(RunNotFoundException.class)
    ResponseEntity<ProblemDetail> handleRunNotFound(RunNotFoundException e) {
        return response(HttpStatus.NOT_FOUND, "run-not-found", "No run exists with the given id.", new HttpHeaders());
    }

    @ExceptionHandler(GenerationBankFailedException.class)
    ResponseEntity<ProblemDetail> handleGenerationBankFailed(GenerationBankFailedException e) {
        return response(HttpStatus.CONFLICT, "bank-failed", "The bank has failed; customers cannot be added.", new HttpHeaders());
    }

    @ExceptionHandler(BankNotFoundException.class)
    ResponseEntity<ProblemDetail> handleBankNotFound(BankNotFoundException e) {
        return response(HttpStatus.NOT_FOUND, "bank-not-found", "No treasury-managed bank exists with the given id.", new HttpHeaders());
    }

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    ResponseEntity<ProblemDetail> handleInvalidIdempotencyKey(InvalidIdempotencyKeyException e) {
        return response(HttpStatus.BAD_REQUEST, "invalid-idempotency-key", "Idempotency-Key must be 1 to 255 printable ASCII characters without spaces.", new HttpHeaders());
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ResponseEntity<ProblemDetail> handleIdempotencyKeyReused(IdempotencyKeyReusedException e) {
        return response(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reused", "This Idempotency-Key was already used with a different request payload.", new HttpHeaders());
    }

    @ExceptionHandler(SimulationBusyException.class)
    ResponseEntity<ProblemDetail> busy(SimulationBusyException e) {
        HttpHeaders extra = new HttpHeaders();
        extra.set(HttpHeaders.RETRY_AFTER, "5");
        return response(HttpStatus.SERVICE_UNAVAILABLE, "simulation-busy",
                "Too many simulation runs are queued or running. Retry later.", extra);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        log.error("Unhandled exception in simulation API", e);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "An unexpected error occurred.",
                new HttpHeaders());
    }

    private static ResponseEntity<ProblemDetail> response(HttpStatus status, String slug, String detail,
                                                          HttpHeaders extra) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE_PREFIX + slug));
        problem.setTitle(titleOf(slug));
        extra.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return ResponseEntity.status(status).headers(extra).body(problem);
    }

    /** "invalid-balance-sheet" becomes "Invalid Balance Sheet". */
    static String titleOf(String slug) {
        StringBuilder title = new StringBuilder();
        for (String word : slug.split("-")) {
            if (!title.isEmpty()) {
                title.append(' ');
            }
            title.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return title.toString();
    }
}
