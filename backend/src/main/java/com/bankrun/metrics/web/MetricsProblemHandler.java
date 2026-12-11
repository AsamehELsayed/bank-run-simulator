package com.bankrun.metrics.web;

import com.bankrun.simulation.RunNotFoundException;
import java.net.URI;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice(basePackageClasses = RunReportController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class MetricsProblemHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(RunNotFoundException.class)
    ResponseEntity<ProblemDetail> runNotFound(RunNotFoundException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND,
                "No run exists with the given id.");
        problem.setType(URI.create("urn:bankrun:problem:run-not-found"));
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
