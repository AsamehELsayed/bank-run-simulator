package com.bankrun.ledger.web;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/** Body of {@code POST /api/accounts/{id}/withdrawals}. Amount in minor units; currency is an ISO-4217 code. */
public record WithdrawalRequestBody(
        @NotNull @Positive Long amountMinor,
        @NotNull @Pattern(regexp = "[A-Z]{3}") String currency) {}
