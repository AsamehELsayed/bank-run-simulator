package com.bankrun.simulation.internal.scenario;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/**
 * Decimal Strings of the scenario schema. Every value is returned at scale 6, which is exact because the
 * patterns allow at most six decimals.
 */
public final class Rates {

	public static final int SCALE = 6;

	private static final Pattern RATE = Pattern.compile("0(\\.\\d{1,6})?|1(\\.0{1,6})?");
	private static final Pattern MULTIPLIER = Pattern.compile("\\d{1,2}(\\.\\d{1,6})?");
	private static final Pattern THRESHOLD = Pattern.compile("\\d{1,3}(\\.\\d{1,6})?");
	private static final BigDecimal MAX_MULTIPLIER = new BigDecimal("10.000000");

	private Rates() {}

	/** A rate or ratio in [0, 1]. @throws IllegalArgumentException if malformed */
	public static BigDecimal rate(String value) {
		return parse(value, RATE, "a decimal string between 0 and 1 with at most 6 decimals");
	}

	/** A multiplier in [0, 10]. @throws IllegalArgumentException if malformed or above 10 */
	public static BigDecimal multiplier(String value) {
		String expected = "a decimal string between 0 and 10 with at most 6 decimals";
		BigDecimal result = parse(value, MULTIPLIER, expected);
		if (result.compareTo(MAX_MULTIPLIER) > 0) {
			throw new IllegalArgumentException("must be " + expected);
		}
		return result;
	}

	/** An LCR threshold in [0, 999.999999]. @throws IllegalArgumentException if malformed */
	public static BigDecimal threshold(String value) {
		return parse(value, THRESHOLD, "a decimal string below 1000 with at most 6 decimals");
	}

	private static BigDecimal parse(String value, Pattern pattern, String expected) {
		if (value == null || !pattern.matcher(value).matches()) {
			throw new IllegalArgumentException("must be " + expected);
		}
		return new BigDecimal(value).setScale(SCALE);
	}
}
