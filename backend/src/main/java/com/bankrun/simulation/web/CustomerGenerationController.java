package com.bankrun.simulation.web;

import com.bankrun.simulation.internal.CustomerGenerationService;
import com.bankrun.simulation.internal.persistence.CustomerGenerationRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CustomerGenerationController {

    record RequestBodyDto(Integer count, Long seed) {}

    record ResponseBodyDto(long generationId, long bankId, int count, long seed, String currency,
                           long totalDepositsMinor, int retail, int sme, int corporate) {}

    private final CustomerGenerationService generations;

    CustomerGenerationController(CustomerGenerationService generations) {
        this.generations = generations;
    }

    @PostMapping("/api/banks/{id}/customers:generate")
    ResponseEntity<ResponseBodyDto> generate(@PathVariable long id, @RequestHeader("Idempotency-Key") String key,
                                             @RequestBody RequestBodyDto body) {
        CustomerGenerationService.Generated result = generations.generate(id, key, body.count(), body.seed());
        CustomerGenerationRepository.Row row = result.row();
        ResponseEntity.BodyBuilder builder = result.replayed()
                ? ResponseEntity.ok().header("Idempotent-Replayed", "true")
                : ResponseEntity.status(HttpStatus.CREATED);
        return builder.body(new ResponseBodyDto(row.id(), row.bankId(), row.customerCount(), row.seed(),
                row.currency(), row.totalDepositsMinor(), row.retailCount(), row.smeCount(), row.corporateCount()));
    }
}
