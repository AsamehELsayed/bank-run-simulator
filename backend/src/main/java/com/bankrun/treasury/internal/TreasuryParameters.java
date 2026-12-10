package com.bankrun.treasury.internal;

import java.math.BigDecimal;

/** Treasury constants. Rates are built from Strings (never doubles). */
public final class TreasuryParameters {

    /** Basel stable retail run-off rate, applied to insured deposits. */
    public static final BigDecimal INSURED_RUNOFF = new BigDecimal("0.050000");
    /** Simplification between Basel less-stable retail (10%) and non-financial corporate (40%). */
    public static final BigDecimal UNINSURED_RUNOFF = new BigDecimal("0.250000");

    public static final String DEFAULT_CB_PENALTY = "0.010000";
    public static final long DEFAULT_INSURANCE_CAP_MINOR = 25_000_000L;

    public static final int STRESS_HORIZON_HOURS = 720;
    public static final int RATE_SCALE = 6;
    public static final int MAX_SEED_DEPOSITS = 1000;

    private TreasuryParameters() {}
}
