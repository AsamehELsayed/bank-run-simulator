package com.bankrun.treasury.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Pattern;

/**
 * Rounding policy (conservative for the bank).
 *
 * <ul>
 *   <li>Money is always a {@code long} of minor units. {@code BigDecimal} is used only for rates and intermediate
 *       products:
 *       <ul>
 *         <li>built with {@code new BigDecimal("...")} or {@code BigDecimal.valueOf(long)} (exact);</li>
 *         <li><b>never</b> {@code new BigDecimal(double)} or {@code valueOf(double)};</li>
 *         <li>every {@code divide} and {@code setScale} has an explicit scale and {@code RoundingMode};</li>
 *         <li>conversion to minor units is {@code setScale(0, mode).longValueExact()}.</li>
 *       </ul></li>
 *   <li><b>FLOOR</b> for anything the bank <em>gets or counts as liquid</em>: haircut-adjusted HQLA, the L2 cap,
 *       sale proceeds, CB capacity and net draw, ladder steps, survival hours.</li>
 *   <li><b>CEILING</b> for anything the bank <em>owes, loses, needs or must give up</em>: book value sold to raise
 *       {@code r}, CB penalty fee, encumbered collateral, stressed outflows, hourly outflow.</li>
 *   <li><b>Ratios</b> (LCR): scale 6, FLOOR, so compliance is never overstated. For example {@code 0.9999995}
 *       reports as {@code 0.999999}.</li>
 *   <li><b>Losses</b> are derived exactly ({@code loss = b - p}), so entries balance without extra rounding.</li>
 *   <li>All quantities are &gt;= 0, so FLOOR = DOWN. The code uses the names FLOOR and CEILING explicitly.</li>
 *   <li>Rates from the DB are read as {@code NUMERIC(9,6)} via {@code getBigDecimal} (scale 6). The API accepts
 *       {@code cbPenaltyRate} as a <b>JSON string</b> matching {@code ^0(\.\d{1,6})?$}, converted with
 *       {@code setScale(6, UNNECESSARY)}.</li>
 * </ul>
 */
public final class RoundingPolicy {

    private static final Pattern RATE = Pattern.compile("^0(\\.\\d{1,6})?$");

    private RoundingPolicy() {}

    /** FLOOR to whole minor units. */
    public static long floorMinor(BigDecimal value) {
        return value.setScale(0, RoundingMode.FLOOR).longValueExact();
    }

    /** CEILING to whole minor units. */
    public static long ceilMinor(BigDecimal value) {
        return value.setScale(0, RoundingMode.CEILING).longValueExact();
    }

    /** Exact product of minor units and a rate (no rounding; round the result with floorMinor/ceilMinor). */
    public static BigDecimal times(long minor, BigDecimal rate) {
        return BigDecimal.valueOf(minor).multiply(rate);
    }

    /** num / den at scale 6, FLOOR; null when den is 0 (undefined). */
    public static BigDecimal ratio(long num, long den) {
        if (den == 0) {
            return null;
        }
        return BigDecimal.valueOf(num).divide(BigDecimal.valueOf(den), TreasuryParameters.RATE_SCALE, RoundingMode.FLOOR);
    }

    /** Parses a rate string in [0, 1) with at most 6 decimals into scale 6. */
    public static BigDecimal rate(String text) {
        if (text == null || !RATE.matcher(text).matches()) {
            throw new IllegalArgumentException("invalid rate: " + text);
        }
        return new BigDecimal(text).setScale(TreasuryParameters.RATE_SCALE, RoundingMode.UNNECESSARY);
    }
}
