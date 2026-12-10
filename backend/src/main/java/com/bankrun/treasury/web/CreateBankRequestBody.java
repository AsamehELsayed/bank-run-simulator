package com.bankrun.treasury.web;

import com.bankrun.treasury.CreateBankCommand;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;

/**
 * Body of {@code POST /api/banks}. Money in minor units; the penalty rate is a String with exactly six decimals.
 * Null optional fields take the defaults: insurance cap 25000000, CB facility on, penalty rate "0.010000".
 */
public record CreateBankRequestBody(
        @NotBlank @Size(min = 1, max = 200) String name,
        @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
        @NotNull @Valid AssetsBody assets,
        @NotNull @Size(max = 1000) List<@NotNull @Valid DepositBody> deposits,
        @PositiveOrZero Long depositInsuranceCapMinor,
        Boolean centralBankFacilityEnabled,
        @Pattern(regexp = "0\\.[0-9]{6}") String cbPenaltyRate) {

    static final long DEFAULT_INSURANCE_CAP_MINOR = 25_000_000L;
    static final boolean DEFAULT_CB_FACILITY_ENABLED = true;
    static final String DEFAULT_CB_PENALTY_RATE = "0.010000";

    /** Initial assets: cash reserve, HQLA L1, HQLA L2A and loans. */
    public record AssetsBody(
            @NotNull @PositiveOrZero Long cashMinor,
            @NotNull @PositiveOrZero Long hqlaL1Minor,
            @NotNull @PositiveOrZero Long hqlaL2aMinor,
            @NotNull @PositiveOrZero Long loansMinor) {}

    /** One seed customer deposit. */
    public record DepositBody(@NotNull @Positive Long balanceMinor) {}

    /** Maps the body to the treasury command; defaults are applied here. */
    CreateBankCommand toCommand(String idempotencyKey) {
        List<Long> balances = new ArrayList<>(deposits.size());
        for (DepositBody deposit : deposits) {
            balances.add(deposit.balanceMinor());
        }
        return new CreateBankCommand(
                name,
                Currency.getInstance(currency),
                assets.cashMinor(),
                assets.hqlaL1Minor(),
                assets.hqlaL2aMinor(),
                assets.loansMinor(),
                balances,
                depositInsuranceCapMinor == null ? DEFAULT_INSURANCE_CAP_MINOR : depositInsuranceCapMinor,
                centralBankFacilityEnabled == null ? DEFAULT_CB_FACILITY_ENABLED : centralBankFacilityEnabled,
                cbPenaltyRate == null ? null : new BigDecimal(cbPenaltyRate),
                idempotencyKey);
    }
}
