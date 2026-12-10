package com.bankrun.ledger.web;

import com.bankrun.common.Money;
import com.bankrun.ledger.RejectReason;
import com.bankrun.ledger.WithdrawalCommand;
import com.bankrun.ledger.WithdrawalResult;
import com.bankrun.ledger.WithdrawalService;
import com.bankrun.ledger.WithdrawalStatus;
import jakarta.validation.Valid;
import java.net.URI;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Customer withdrawals over HTTP. Errors are mapped by {@link LedgerProblemHandler}. */
@RestController
@RequestMapping("/api/accounts")
class WithdrawalController {

    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    static final String REPLAYED_HEADER = "Idempotent-Replayed";
    static final URI INSUFFICIENT_FUNDS_TYPE = URI.create("urn:bankrun:problem:insufficient-funds");

    static final URI BANK_FAILED_TYPE = URI.create("urn:bankrun:problem:bank-failed");

    private static final String REQUESTED_BY = "api";

    private final WithdrawalService withdrawals;

    WithdrawalController(WithdrawalService withdrawals) {
        this.withdrawals = withdrawals;
    }

    @PostMapping("/{id}/withdrawals")
    ResponseEntity<Object> withdraw(@PathVariable("id") long accountId,
                                    @RequestHeader(IDEMPOTENCY_KEY_HEADER) String key,
                                    @Valid @RequestBody WithdrawalRequestBody body) {
        Money amount = Money.of(body.amountMinor(), body.currency());
        WithdrawalResult result = withdrawals.withdraw(
                new WithdrawalCommand(accountId, amount, key, REQUESTED_BY));

        HttpHeaders headers = new HttpHeaders();
        if (result.replayed()) {
            headers.set(REPLAYED_HEADER, "true");
        }
        if (result.status() == WithdrawalStatus.REJECTED) {
            headers.setContentType(MediaType.APPLICATION_PROBLEM_JSON);
            if (result.rejectReason() == RejectReason.BANK_FAILED) {
                return new ResponseEntity<>(bankFailedProblem(result), headers, HttpStatus.SERVICE_UNAVAILABLE);
            }
            return new ResponseEntity<>(rejectedProblem(result), headers, HttpStatus.CONFLICT);
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpStatus status = result.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return new ResponseEntity<>(WithdrawalResponseBody.from(result), headers, status);
    }

    private static ProblemDetail rejectedProblem(WithdrawalResult result) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "The withdrawal was rejected: the customer account has insufficient funds.");
        problem.setType(INSUFFICIENT_FUNDS_TYPE);
        problem.setTitle("Insufficient Funds");
        // not "status": that key is RFC 9457's HTTP status code
        problem.setProperty("withdrawalStatus", result.status().name());
        problem.setProperty("withdrawalId", result.withdrawalId());
        problem.setProperty("accountId", result.accountId());
        problem.setProperty("rejectReason", result.rejectReason().name());
        problem.setProperty("requestedAt", result.requestedAt());
        return problem;
    }

    /** Terminal: no Retry-After, the bank will not come back. */
    private static ProblemDetail bankFailedProblem(WithdrawalResult result) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "The withdrawal was rejected: the bank has failed and no longer processes withdrawals.");
        problem.setType(BANK_FAILED_TYPE);
        problem.setTitle("Bank Failed");
        problem.setProperty("withdrawalStatus", result.status().name());
        problem.setProperty("withdrawalId", result.withdrawalId());
        problem.setProperty("accountId", result.accountId());
        problem.setProperty("rejectReason", result.rejectReason().name());
        problem.setProperty("requestedAt", result.requestedAt());
        return problem;
    }
}
