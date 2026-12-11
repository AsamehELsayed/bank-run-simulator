package com.bankrun.simulation.internal.scenario;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bankrun.simulation.InvalidScenarioException;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class ScenarioJsonTests {

	/** The D11 example. */
	private static final String SVB = """
			{"schemaVersion":1,"code":"SVB_LIKE","name":"SVB-like run","description":"Uninsured-heavy bank, rumor at h0, no CB facility",
			 "defaultSeed":42,"customers":100000,"durationHours":48,"tickMinutes":5,"currency":"USD",
			 "balanceSheet":{"cashRatio":"0.050000","hqlaL1Ratio":"0.050000","hqlaL2aRatio":"0.100000","loansRatio":"0.880000"},
			 "behaviour":{"baseRatePerHour":"0.000020",
			   "shocks":[{"atHour":0,"peakPerHour":"0.010000","decayHours":24}],
			   "contagionPerHour":"0.050000","contagionWindowHours":6,"uninsuredPenaltyPerHour":"0.002000",
			   "segmentMultiplier":{"RETAIL":"1.000000","SME":"1.500000","CORPORATE":"3.000000"},
			   "withdrawFraction":{"min":"0.500000","max":"1.000000"}},
			 "policy":{"depositInsuranceCapMinor":25000000,
			   "centralBankFacility":{"enabled":false,"penaltyRate":"0.010000","toggleAtHour":null},
			   "withdrawalLimitPerDayMinor":null,
			   "withdrawalGate":{"closeAtHour":null,"closeWhenLcrBelow":null,"reopenAfterHours":null},
			   "depositRateRaise":{"atHour":null,"bps":0,"reliefPerHourPerBp":"0.000002"}}}
			""";

	@Test
	void exampleParses() {
		ScenarioParams p = ScenarioJson.parse(SVB);

		assertThat(p.code()).isEqualTo("SVB_LIKE");
		assertThat(p.defaultSeed()).isEqualTo(42L);
		assertThat(p.customers()).isEqualTo(100_000);
		assertThat(p.balanceSheet().loansRatio()).isEqualTo(new BigDecimal("0.880000"));
		assertThat(p.behaviour().shocks()).containsExactly(
				new ScenarioParams.Shock(0, new BigDecimal("0.010000"), 24));
		assertThat(p.behaviour().segmentMultiplier().corporate()).isEqualTo(new BigDecimal("3.000000"));
		assertThat(p.policy().depositInsuranceCapMinor()).isEqualTo(25_000_000L);
		assertThat(p.policy().withdrawalLimitPerDayMinor()).isNull();
		assertThat(p.policy().withdrawalGate().closeWhenLcrBelow()).isNull();
	}

	@Test
	void canonicalFormIsStable() {
		ScenarioParams p = ScenarioJson.parse(SVB);
		String canonical = ScenarioJson.canonicalJson(p);

		assertThat(canonical).startsWith("{\"balanceSheet\":{\"cashRatio\":\"0.050000\"").doesNotContain("\n");
		assertThat(ScenarioJson.parse(canonical)).isEqualTo(p);
		assertThat(ScenarioJson.normalize(canonical)).isEqualTo(canonical);
		assertThat(ScenarioJson.sha256(p)).matches("[0-9a-f]{64}");
	}

	@Test
	void keyOrderWhitespaceAndAbsentNullsDoNotChangeTheSha() {
		String reordered = changed("\"schemaVersion\":1,\"code\":\"SVB_LIKE\",",
				"\"code\":\"SVB_LIKE\",\n  \"schemaVersion\" : 1 ,")
				.replace("\"min\":\"0.500000\",\"max\":\"1.000000\"", "\"max\":\"1\", \"min\":\"0.5\"")
				.replace(",\"toggleAtHour\":null", "")
				.replace("\"withdrawalLimitPerDayMinor\":null,", "");

		assertThat(sha(reordered)).isEqualTo(sha(SVB));
		assertThat(sha(changed("\"defaultSeed\":42", "\"defaultSeed\":43"))).isNotEqualTo(sha(SVB));
	}

	@Test
	void shortDecimalsNormalizeToScaleSix() {
		String json = changed("\"cashRatio\":\"0.050000\"", "\"cashRatio\":\"0.1\"");

		assertThat(ScenarioJson.normalize(json)).contains("\"cashRatio\":\"0.100000\"");
		assertThat(Rates.rate("1")).isEqualTo(new BigDecimal("1.000000"));
		assertThat(Rates.multiplier("10")).isEqualTo(new BigDecimal("10.000000"));
	}

	@Test
	void documentAndTypeRules() {
		rejects("not json", "$");
		rejects("[]", "$");
		rejects(SVB + " {}", "$");
		rejects(changed("\"customers\":100000", "\"customers\":100000,\"customers\":1"), "$");
		rejects(changed("\"customers\":100000", "\"customers\":100000,\"extra\":1"), "extra");
		rejects(changed("\"defaultSeed\":42,", ""), "defaultSeed");
		rejects(changed("\"customers\":100000", "\"customers\":\"100000\""), "customers");
		rejects(changed("\"enabled\":false", "\"enabled\":\"false\""), "policy.centralBankFacility.enabled");
		rejects(changed("\"cashRatio\":\"0.050000\"", "\"cashRatio\":0.05"), "balanceSheet.cashRatio");
		rejects(changed("\"cashRatio\":\"0.050000\"", "\"cashRatio\":\"0.0500000\""), "balanceSheet.cashRatio");
		rejects(changed("\"cashRatio\":\"0.050000\"", "\"cashRatio\":\"-0.05\""), "balanceSheet.cashRatio");
		rejects(changed("\"baseRatePerHour\":\"0.000020\"", "\"baseRatePerHour\":\"1.1\""), "behaviour.baseRatePerHour");
		rejects(changed("\"SME\":\"1.500000\"", "\"SME\":\"10.000001\""), "behaviour.segmentMultiplier.SME");
		rejects(changed("\"closeWhenLcrBelow\":null", "\"closeWhenLcrBelow\":\"1000\""),
				"policy.withdrawalGate.closeWhenLcrBelow");
	}

	@Test
	void floatMoneyIsRejected() {
		rejects(changed("25000000", "25000000.0"), "policy.depositInsuranceCapMinor");
		rejects(changed("25000000", "2.5e7"), "policy.depositInsuranceCapMinor");
		rejects(changed("\"withdrawalLimitPerDayMinor\":null", "\"withdrawalLimitPerDayMinor\":10.5"),
				"policy.withdrawalLimitPerDayMinor");
	}

	@Test
	void scenarioRules() {
		rejects(changed("\"schemaVersion\":1", "\"schemaVersion\":2"), "schemaVersion");
		rejects(changed("\"SVB_LIKE\"", "\"svb\""), "code");
		rejects(changed("\"SVB-like run\"", "\" \""), "name");
		rejects(changed("Uninsured-heavy", "x".repeat(2001)), "description");
		rejects(changed("\"customers\":100000", "\"customers\":0"), "customers");
		rejects(changed("\"customers\":100000", "\"customers\":1000001"), "customers");
		rejects(changed("\"durationHours\":48", "\"durationHours\":169"), "durationHours");
		rejects(changed("\"tickMinutes\":5", "\"tickMinutes\":10"), "tickMinutes");
		rejects(changed("\"USD\"", "\"ABC\""), "currency");
		rejects(changed("\"loansRatio\":\"0.880000\"", "\"loansRatio\":\"0.800000\""), "balanceSheet");
	}

	@Test
	void behaviourRules() {
		String shock = "{\"atHour\":0,\"peakPerHour\":\"0.010000\",\"decayHours\":24}";
		rejects(changed(shock, (shock + ",").repeat(10) + shock), "behaviour.shocks");
		rejects(changed("\"atHour\":0,", "\"atHour\":48,"), "behaviour.shocks[0].atHour");
		rejects(changed("\"decayHours\":24", "\"decayHours\":0"), "behaviour.shocks[0].decayHours");
		rejects(changed("\"contagionWindowHours\":6", "\"contagionWindowHours\":49"), "behaviour.contagionWindowHours");
		rejects(changed("\"min\":\"0.500000\"", "\"min\":\"0\""), "behaviour.withdrawFraction.min");
		rejects(changed("\"max\":\"1.000000\"", "\"max\":\"0.400000\""), "behaviour.withdrawFraction.max");
	}

	@Test
	void policyRules() {
		rejects(changed("25000000", "-1"), "policy.depositInsuranceCapMinor");
		rejects(changed("25000000", "10000000000001"), "policy.depositInsuranceCapMinor");
		rejects(changed("\"penaltyRate\":\"0.010000\"", "\"penaltyRate\":\"1\""),
				"policy.centralBankFacility.penaltyRate");
		rejects(changed("\"toggleAtHour\":null", "\"toggleAtHour\":-1"), "policy.centralBankFacility.toggleAtHour");
		rejects(changed("\"withdrawalLimitPerDayMinor\":null", "\"withdrawalLimitPerDayMinor\":0"),
				"policy.withdrawalLimitPerDayMinor");
		rejects(changed("\"reopenAfterHours\":null", "\"reopenAfterHours\":0"),
				"policy.withdrawalGate.reopenAfterHours");
		rejects(changed("\"bps\":0", "\"bps\":1001"), "policy.depositRateRaise.bps");
	}

	@Test
	void overridesReplaceValuesAndTheWholePolicy() {
		ScenarioParams base = ScenarioJson.parse(SVB);
		ScenarioParams.Policy policy = ScenarioJson.parsePolicy("""
				{"depositInsuranceCapMinor":0,
				 "centralBankFacility":{"enabled":true,"penaltyRate":"0.02"},
				 "withdrawalLimitPerDayMinor":500,
				 "withdrawalGate":{"closeWhenLcrBelow":"0.8"},
				 "depositRateRaise":{"bps":50,"reliefPerHourPerBp":"0.000002"}}
				""");

		ScenarioParams effective = ScenarioJson.applyOverrides(base, 7L, 10, 3, policy);

		assertThat(effective.defaultSeed()).isEqualTo(7L);
		assertThat(effective.customers()).isEqualTo(10);
		assertThat(effective.durationHours()).isEqualTo(3);
		assertThat(effective.policy()).isEqualTo(policy);
		assertThat(effective.policy().centralBankFacility().toggleAtHour()).isNull();
		assertThat(ScenarioJson.applyOverrides(base, null, null, null, null)).isEqualTo(base);
		assertThatThrownBy(() -> ScenarioJson.applyOverrides(base, null, 0, null, null))
				.isInstanceOf(InvalidScenarioException.class);
		assertThatThrownBy(() -> ScenarioJson.parsePolicy("{}")).isInstanceOf(InvalidScenarioException.class);
	}

	private static String sha(String json) {
		return ScenarioJson.sha256(ScenarioJson.parse(json));
	}

	private static String changed(String target, String replacement) {
		assertThat(SVB).contains(target);
		return SVB.replace(target, replacement);
	}

	private static void rejects(String json, String field) {
		assertThatThrownBy(() -> ScenarioJson.parse(json))
				.isInstanceOfSatisfying(InvalidScenarioException.class, e -> assertThat(e.field()).isEqualTo(field));
	}
}
