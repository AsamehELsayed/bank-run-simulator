package com.bankrun.treasury.web;

import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.treasury.BankNotFoundException;
import com.bankrun.treasury.InvalidBalanceSheetException;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps treasury domain errors of {@link BankController} to RFC 9457 problem responses (M2 plan, HTTP contract).
 * Scoped to {@link BankController} only, so the ledger endpoints keep their own mapping.
 * Spring MVC exceptions (validation, unreadable bodies, missing headers) come from the inherited
 * {@link ResponseEntityExceptionHandler}. Details never contain SQL or stack traces.
 */
@RestControllerAdvice(assignableTypes = BankController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class TreasuryProblemHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(TreasuryProblemHandler.class);

    private static final String TYPE_PREFIX = "urn:bankrun:problem:";

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    ResponseEntity<ProblemDetail> invalidKey(InvalidIdempotencyKeyException e) {
        return response(HttpStatus.BAD_REQUEST, "invalid-idempotency-key",
                "Idempotency-Key must be 1 to 255 printable ASCII characters without spaces.", new HttpHeaders());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ProblemDetail> invalidRequest(IllegalArgumentException e) {
        return response(HttpStatus.BAD_REQUEST, "invalid-request",
                "The request contains an invalid value, such as an unknown currency code or a negative amount.",
                new HttpHeaders());
    }

    @ExceptionHandler(InvalidBalanceSheetException.class)
    ResponseEntity<ProblemDetail> invalidBalanceSheet(InvalidBalanceSheetException e) {
        return response(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-balance-sheet",
                "The initial balance sheet is not acceptable: the derived equity must be positive and the amounts must not overflow.",
                new HttpHeaders());
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ResponseEntity<ProblemDetail> keyReused(IdempotencyKeyReusedException e) {
        return response(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reused",
                "This Idempotency-Key was already used with a different request payload.", new HttpHeaders());
    }

    @ExceptionHandler(BankNotFoundException.class)
    ResponseEntity<ProblemDetail> bankNotFound(BankNotFoundException e) {
        return response(HttpStatus.NOT_FOUND, "bank-not-found", "No treasury-managed bank exists with the given id.",
                new HttpHeaders());
    }

    /** Lock timeouts, deadlocks and an exhausted or unreachable connection pool: retryable. */
    @ExceptionHandler({PessimisticLockingFailureException.class, TransientDataAccessException.class,
            CannotGetJdbcConnectionException.class, DataAccessResourceFailureException.class})
    ResponseEntity<ProblemDetail> ledgerBusy(Exception e) {
        HttpHeaders extra = new HttpHeaders();
        extra.set(HttpHeaders.RETRY_AFTER, "1");
        return response(HttpStatus.SERVICE_UNAVAILABLE, "ledger-busy",
                "The ledger is busy with concurrent updates. Retry after a short delay.", extra);
    }

    /**
     * Last resort: a generic 500 problem without internals. Spring MVC's own exceptions never reach this method:
     * the inherited {@link ResponseEntityExceptionHandler} handlers are more specific than {@code Exception.class}.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        log.error("Unhandled exception in treasury API", e);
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
