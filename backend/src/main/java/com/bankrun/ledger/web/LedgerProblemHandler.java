package com.bankrun.ledger.web;

import com.bankrun.common.CurrencyMismatchException;
import com.bankrun.ledger.AccountNotFoundException;
import com.bankrun.ledger.AccountNotWithdrawableException;
import com.bankrun.ledger.IdempotencyKeyReusedException;
import com.bankrun.ledger.InsufficientLiquidityException;
import com.bankrun.ledger.InvalidIdempotencyKeyException;
import com.bankrun.ledger.WithdrawalGateClosedException;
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
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps ledger domain errors to RFC 9457 problem responses (M1 plan, "Error to status mapping"). Spring MVC exceptions
 * (validation, unreadable bodies, missing headers) are handled by the inherited
 * {@link ResponseEntityExceptionHandler} mapping, everything else unknown becomes a generic 500. Details never contain SQL or stack traces.
 */
@RestControllerAdvice(basePackageClasses = WithdrawalController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class LedgerProblemHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(LedgerProblemHandler.class);
    private static final String TYPE_PREFIX = "urn:bankrun:problem:";

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    ResponseEntity<ProblemDetail> invalidKey(InvalidIdempotencyKeyException e) {
        return response(HttpStatus.BAD_REQUEST, "invalid-idempotency-key",
                "Idempotency-Key must be 1 to 255 printable ASCII characters without spaces.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ProblemDetail> invalidRequest(IllegalArgumentException e) {
        return response(HttpStatus.BAD_REQUEST, "invalid-request",
                "The request contains an invalid value, such as an unknown currency code or a non-positive amount.");
    }

    @ExceptionHandler(AccountNotFoundException.class)
    ResponseEntity<ProblemDetail> accountNotFound(AccountNotFoundException e) {
        return response(HttpStatus.NOT_FOUND, "account-not-found", "No account exists with the given id.");
    }

    @ExceptionHandler(AccountNotWithdrawableException.class)
    ResponseEntity<ProblemDetail> notWithdrawable(AccountNotWithdrawableException e) {
        return response(HttpStatus.UNPROCESSABLE_ENTITY, "account-not-withdrawable",
                "Only customer deposit accounts can be withdrawn from.");
    }

    @ExceptionHandler(CurrencyMismatchException.class)
    ResponseEntity<ProblemDetail> currencyMismatch(CurrencyMismatchException e) {
        return response(HttpStatus.UNPROCESSABLE_ENTITY, "currency-mismatch",
                "The requested currency does not match the account currency.");
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ResponseEntity<ProblemDetail> keyReused(IdempotencyKeyReusedException e) {
        return response(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reused",
                "This Idempotency-Key was already used with a different account, amount or currency.");
    }

    /** Lock timeouts, deadlocks, query timeouts and an exhausted or unreachable connection pool: retryable. */
    @ExceptionHandler({PessimisticLockingFailureException.class, TransientDataAccessException.class,
            CannotGetJdbcConnectionException.class, DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<ProblemDetail> ledgerBusy(Exception e) {
        if (!(e instanceof PessimisticLockingFailureException)) {
            log.warn("Ledger unavailable, answering 503: {}", e.toString());
        }
        HttpHeaders extra = new HttpHeaders();
        extra.set(HttpHeaders.RETRY_AFTER, "1");
        return response(HttpStatus.SERVICE_UNAVAILABLE, "ledger-busy",
                "The ledger is busy with concurrent updates. Retry after a short delay.", extra);
    }

    @ExceptionHandler(WithdrawalGateClosedException.class)
    ResponseEntity<ProblemDetail> gateClosed(WithdrawalGateClosedException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.LOCKED, e.getMessage());
        problem.setType(URI.create(TYPE_PREFIX + "withdrawal-gate-closed"));
        problem.setProperty("bankId", e.bankId());
        problem.setProperty("accountId", e.accountId());
        return ResponseEntity.status(HttpStatus.LOCKED).body(problem);
    }

    @ExceptionHandler(InsufficientLiquidityException.class)
    ResponseEntity<ProblemDetail> insufficientLiquidity(InsufficientLiquidityException e) {
        return response(HttpStatus.SERVICE_UNAVAILABLE, "insufficient-liquidity",
                "The bank's cash reserve cannot cover this withdrawal right now.");
    }

    /**
     * Last resort: a generic 500 problem without internals. Spring MVC's own exceptions (missing header, bad
     * body, unsupported media type, ...) never reach this method: this class extends
     * {@link ResponseEntityExceptionHandler}, whose more specific handlers win over {@code Exception.class}.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        log.error("Unhandled exception in ledger API", e);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected error occurred.");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).headers(headers).body(problem);
    }

    private static ResponseEntity<ProblemDetail> response(HttpStatus status, String slug, String detail) {
        return response(status, slug, detail, new HttpHeaders());
    }

    private static ResponseEntity<ProblemDetail> response(HttpStatus status, String slug, String detail,
                                                          HttpHeaders extra) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(TYPE_PREFIX + slug));
        problem.setTitle(titleOf(slug));
        extra.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        return ResponseEntity.status(status).headers(extra).body(problem);
    }

    /** "invalid-idempotency-key" becomes "Invalid Idempotency Key". */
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
