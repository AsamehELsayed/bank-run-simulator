package com.bankrun.treasury.web;

import com.bankrun.treasury.CreatedBank;
import com.bankrun.treasury.LiquidityReport;
import com.bankrun.treasury.TreasuryService;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Bank creation and liquidity over HTTP. Errors are mapped by {@link TreasuryProblemHandler}. */
@RestController
@RequestMapping("/api/banks")
class BankController {

    static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final TreasuryService treasury;

    BankController(TreasuryService treasury) {
        this.treasury = treasury;
    }

    @PostMapping
    ResponseEntity<CreatedBankResponseBody> create(@RequestHeader(IDEMPOTENCY_KEY_HEADER) String key,
                                                   @Valid @RequestBody CreateBankRequestBody body) {
        CreatedBank created = treasury.createBank(body.toCommand(key));

        HttpHeaders headers = new HttpHeaders();
        if (created.replayed()) {
            headers.set(REPLAYED_HEADER, "true");
        }
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpStatus status = created.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return new ResponseEntity<>(CreatedBankResponseBody.from(created), headers, status);
    }

    @GetMapping("/{id}/liquidity")
    ResponseEntity<LiquidityResponseBody> liquidity(@PathVariable("id") long bankId) {
        LiquidityReport report = treasury.liquidity(bankId);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(LiquidityResponseBody.from(report));
    }
}
