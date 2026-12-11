package com.bankrun.simulation.internal.scenario;

import com.bankrun.simulation.InvalidScenarioException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parsing, validation and canonical form of scenario JSON (schemaVersion 1). Types are checked strictly
 * here, independently of the application's Jackson settings: rates must be strings, integers must be
 * JSON integers, unknown and duplicate fields are rejected. Optional fields may be absent or null; the
 * canonical form always writes them.
 */
public final class ScenarioJson {

	private static final JsonMapper MAPPER = JsonMapper.builder()
			.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
			.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
			.enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
			.enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
			.build();

	private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,39}");
	private static final BigDecimal MIN_ASSET_RATIO_SUM = new BigDecimal("1.010000");
	private static final long MAX_INSURANCE_CAP_MINOR = 10_000_000_000_000L;
	private static final int MAX_HOURS = 168;

	private ScenarioJson() {}

	public static ScenarioParams parse(String json) {
		ScenarioParams params = readParams(root(json));
		validate(params);
		return params;
	}

	/**
	 * Parses a stand-alone {@code policy} object (run override). {@link #applyOverrides} validates the
	 * resulting scenario again.
	 */
	public static ScenarioParams.Policy parsePolicy(String json) {
		ScenarioParams.Policy policy = readPolicy(new Obj(root(json), "policy"));
		validatePolicy(policy);
		return policy;
	}

	/** Parses and returns the canonical JSON text. */
	public static String normalize(String json) {
		return canonicalJson(parse(json));
	}

	/** Compact JSON with sorted keys and six-decimal rate strings. */
	public static String canonicalJson(ScenarioParams params) {
		return MAPPER.writeValueAsString(tree(params));
	}

	/** Lower-case hex SHA-256 of {@link #canonicalJson} in UTF-8. */
	public static String sha256(ScenarioParams params) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(canonicalJson(params).getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 not available", e);
		}
	}

	/** Returns the effective parameters; null arguments keep the scenario's value. The result is re-validated. */
	public static ScenarioParams applyOverrides(ScenarioParams base, Long seed, Integer customers,
			Integer durationHours, ScenarioParams.Policy policy) {
		ScenarioParams result = new ScenarioParams(base.schemaVersion(), base.code(), base.name(), base.description(),
				seed == null ? base.defaultSeed() : seed,
				customers == null ? base.customers() : customers,
				durationHours == null ? base.durationHours() : durationHours,
				base.tickMinutes(), base.currency(), base.balanceSheet(), base.behaviour(),
				policy == null ? base.policy() : policy);
		validate(result);
		return result;
	}

	// ---- reading ----

	private static JsonNode root(String json) {
		if (json == null) {
			throw new InvalidScenarioException("$", "document is required");
		}
		try {
			return MAPPER.readTree(json);
		}
		catch (JacksonException e) {
			throw new InvalidScenarioException("$", "malformed JSON");
		}
	}

	private static ScenarioParams readParams(JsonNode node) {
		Obj o = new Obj(node, "");
		o.only("schemaVersion", "code", "name", "description", "defaultSeed", "customers", "durationHours",
				"tickMinutes", "currency", "balanceSheet", "behaviour", "policy");
		Obj sheet = o.object("balanceSheet");
		sheet.only("cashRatio", "hqlaL1Ratio", "hqlaL2aRatio", "loansRatio");
		return new ScenarioParams(
				o.integer("schemaVersion"),
				o.optional("code", o::string),
				o.string("name"),
				o.optional("description", o::string),
				o.longValue("defaultSeed"),
				o.integer("customers"),
				o.integer("durationHours"),
				o.integer("tickMinutes"),
				o.string("currency"),
				new ScenarioParams.BalanceSheet(sheet.rate("cashRatio"), sheet.rate("hqlaL1Ratio"),
						sheet.rate("hqlaL2aRatio"), sheet.rate("loansRatio")),
				readBehaviour(o.object("behaviour")),
				readPolicy(o.object("policy")));
	}

	private static ScenarioParams.Behaviour readBehaviour(Obj o) {
		o.only("baseRatePerHour", "shocks", "contagionPerHour", "contagionWindowHours", "uninsuredPenaltyPerHour",
				"segmentMultiplier", "withdrawFraction");
		List<ScenarioParams.Shock> shocks = new ArrayList<>();
		for (Obj shock : o.objects("shocks")) {
			shock.only("atHour", "peakPerHour", "decayHours");
			shocks.add(new ScenarioParams.Shock(shock.integer("atHour"), shock.rate("peakPerHour"),
					shock.integer("decayHours")));
		}
		Obj segments = o.object("segmentMultiplier");
		segments.only("RETAIL", "SME", "CORPORATE");
		Obj fraction = o.object("withdrawFraction");
		fraction.only("min", "max");
		return new ScenarioParams.Behaviour(
				o.rate("baseRatePerHour"),
				shocks,
				o.rate("contagionPerHour"),
				o.integer("contagionWindowHours"),
				o.rate("uninsuredPenaltyPerHour"),
				new ScenarioParams.SegmentMultiplier(segments.multiplier("RETAIL"), segments.multiplier("SME"),
						segments.multiplier("CORPORATE")),
				new ScenarioParams.WithdrawFraction(fraction.rate("min"), fraction.rate("max")));
	}

	private static ScenarioParams.Policy readPolicy(Obj o) {
		o.only("depositInsuranceCapMinor", "centralBankFacility", "withdrawalLimitPerDayMinor", "withdrawalGate",
				"depositRateRaise");
		Obj cb = o.object("centralBankFacility");
		cb.only("enabled", "penaltyRate", "toggleAtHour");
		Obj gate = o.object("withdrawalGate");
		gate.only("closeAtHour", "closeWhenLcrBelow", "reopenAfterHours");
		Obj raise = o.object("depositRateRaise");
		raise.only("atHour", "bps", "reliefPerHourPerBp");
		return new ScenarioParams.Policy(
				o.longValue("depositInsuranceCapMinor"),
				new ScenarioParams.CentralBankFacility(cb.bool("enabled"), cb.rate("penaltyRate"),
						cb.optional("toggleAtHour", cb::integer)),
				o.optional("withdrawalLimitPerDayMinor", o::longValue),
				new ScenarioParams.WithdrawalGate(gate.optional("closeAtHour", gate::integer),
						gate.optional("closeWhenLcrBelow", gate::threshold),
						gate.optional("reopenAfterHours", gate::integer)),
				new ScenarioParams.DepositRateRaise(raise.optional("atHour", raise::integer), raise.integer("bps"),
						raise.rate("reliefPerHourPerBp")));
	}

	/** A JSON object together with its field path, for error messages. */
	private record Obj(JsonNode node, String path) {

		Obj {
			if (!node.isObject()) {
				throw new InvalidScenarioException(path.isEmpty() ? "$" : path, "must be an object");
			}
		}

		String at(String name) {
			return path.isEmpty() ? name : path + "." + name;
		}

		void only(String... names) {
			Set<String> allowed = Set.of(names);
			for (String name : node.propertyNames()) {
				if (!allowed.contains(name)) {
					throw new InvalidScenarioException(at(name), "unknown field");
				}
			}
		}

		private JsonNode required(String name) {
			JsonNode value = node.get(name);
			if (value == null || value.isNull()) {
				throw new InvalidScenarioException(at(name), "is required");
			}
			return value;
		}

		<T> T optional(String name, Function<String, T> reader) {
			JsonNode value = node.get(name);
			return value == null || value.isNull() ? null : reader.apply(name);
		}

		Obj object(String name) {
			return new Obj(required(name), at(name));
		}

		List<Obj> objects(String name) {
			JsonNode array = required(name);
			if (!array.isArray()) {
				throw new InvalidScenarioException(at(name), "must be an array");
			}
			List<Obj> result = new ArrayList<>(array.size());
			for (int i = 0; i < array.size(); i++) {
				result.add(new Obj(array.get(i), at(name) + "[" + i + "]"));
			}
			return result;
		}

		String string(String name) {
			JsonNode value = required(name);
			if (!value.isString()) {
				throw new InvalidScenarioException(at(name), "must be a string");
			}
			return value.stringValue();
		}

		boolean bool(String name) {
			JsonNode value = required(name);
			if (!value.isBoolean()) {
				throw new InvalidScenarioException(at(name), "must be a boolean");
			}
			return value.booleanValue();
		}

		long longValue(String name) {
			JsonNode value = required(name);
			if (!value.isIntegralNumber() || !value.canConvertToLong()) {
				throw new InvalidScenarioException(at(name), "must be an integer");
			}
			return value.longValue();
		}

		int integer(String name) {
			long value = longValue(name);
			if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
				throw new InvalidScenarioException(at(name), "is out of range");
			}
			return (int) value;
		}

		BigDecimal rate(String name) {
			return decimal(name, Rates::rate);
		}

		BigDecimal multiplier(String name) {
			return decimal(name, Rates::multiplier);
		}

		BigDecimal threshold(String name) {
			return decimal(name, Rates::threshold);
		}

		private BigDecimal decimal(String name, Function<String, BigDecimal> parser) {
			String value = string(name);
			try {
				return parser.apply(value);
			}
			catch (IllegalArgumentException e) {
				throw new InvalidScenarioException(at(name), e.getMessage());
			}
		}
	}

	// ---- validation ----

	private static void validate(ScenarioParams p) {
		require(p.schemaVersion() == 1, "schemaVersion", "must be 1");
		require(p.code() == null || CODE.matcher(p.code()).matches(), "code", "must match " + CODE.pattern());
		require(!p.name().isBlank() && length(p.name()) <= 200, "name", "must have 1 to 200 characters");
		require(p.name().indexOf('\0') < 0, "name", "must not contain NUL");
		if (p.description() != null) {
			require(length(p.description()) <= 2000, "description", "must have at most 2000 characters");
			require(p.description().indexOf('\0') < 0, "description", "must not contain NUL");
		}
		range(p.customers(), 1, 1_000_000, "customers");
		range(p.durationHours(), 1, MAX_HOURS, "durationHours");
		require(p.tickMinutes() == 1 || p.tickMinutes() == 5 || p.tickMinutes() == 15, "tickMinutes",
				"must be 1, 5 or 15");
		require(isCurrency(p.currency()), "currency", "must be an ISO-4217 code");

		ScenarioParams.BalanceSheet sheet = p.balanceSheet();
		BigDecimal sum = sheet.cashRatio().add(sheet.hqlaL1Ratio()).add(sheet.hqlaL2aRatio()).add(sheet.loansRatio());
		require(sum.compareTo(MIN_ASSET_RATIO_SUM) >= 0, "balanceSheet",
				"asset ratios must sum to at least " + MIN_ASSET_RATIO_SUM.toPlainString());

		ScenarioParams.Behaviour behaviour = p.behaviour();
		require(behaviour.shocks().size() <= 10, "behaviour.shocks", "at most 10 shocks");
		for (int i = 0; i < behaviour.shocks().size(); i++) {
			ScenarioParams.Shock shock = behaviour.shocks().get(i);
			String path = "behaviour.shocks[" + i + "]";
			range(shock.atHour(), 0, p.durationHours() - 1, path + ".atHour");
			range(shock.decayHours(), 1, MAX_HOURS, path + ".decayHours");
		}
		range(behaviour.contagionWindowHours(), 1, 48, "behaviour.contagionWindowHours");
		ScenarioParams.WithdrawFraction fraction = behaviour.withdrawFraction();
		require(fraction.min().signum() > 0, "behaviour.withdrawFraction.min", "must be greater than 0");
		require(fraction.min().compareTo(fraction.max()) <= 0, "behaviour.withdrawFraction.max",
				"must not be less than min");

		validatePolicy(p.policy());
	}

	/** Event hours other than shocks may lie beyond a (shortened) run; such events simply never fire. */
	private static void validatePolicy(ScenarioParams.Policy policy) {
		range(policy.depositInsuranceCapMinor(), 0, MAX_INSURANCE_CAP_MINOR, "policy.depositInsuranceCapMinor");
		require(policy.centralBankFacility().penaltyRate().compareTo(BigDecimal.ONE) < 0,
				"policy.centralBankFacility.penaltyRate", "must be less than 1");
		hour(policy.centralBankFacility().toggleAtHour(), 0, "policy.centralBankFacility.toggleAtHour");
		require(policy.withdrawalLimitPerDayMinor() == null || policy.withdrawalLimitPerDayMinor() > 0,
				"policy.withdrawalLimitPerDayMinor", "must be null or greater than 0");
		hour(policy.withdrawalGate().closeAtHour(), 0, "policy.withdrawalGate.closeAtHour");
		hour(policy.withdrawalGate().reopenAfterHours(), 1, "policy.withdrawalGate.reopenAfterHours");
		hour(policy.depositRateRaise().atHour(), 0, "policy.depositRateRaise.atHour");
		range(policy.depositRateRaise().bps(), 0, 1000, "policy.depositRateRaise.bps");
	}

	private static void hour(Integer value, int min, String field) {
		if (value != null) {
			range(value, min, MAX_HOURS, field);
		}
	}

	private static void range(long value, long min, long max, String field) {
		require(value >= min && value <= max, field, "must be between " + min + " and " + max);
	}

	private static void require(boolean condition, String field, String reason) {
		if (!condition) {
			throw new InvalidScenarioException(field, reason);
		}
	}

	private static int length(String value) {
		return value.codePointCount(0, value.length());
	}

	private static boolean isCurrency(String code) {
		try {
			Currency.getInstance(code);
			return true;
		}
		catch (IllegalArgumentException e) {
			return false;
		}
	}

	// ---- canonical form ----

	private static Map<String, Object> tree(ScenarioParams p) {
		ScenarioParams.BalanceSheet sheet = p.balanceSheet();
		ScenarioParams.Behaviour b = p.behaviour();
		ScenarioParams.Policy policy = p.policy();
		ScenarioParams.CentralBankFacility cb = policy.centralBankFacility();
		ScenarioParams.WithdrawalGate gate = policy.withdrawalGate();
		ScenarioParams.DepositRateRaise raise = policy.depositRateRaise();
		return map(
				"schemaVersion", p.schemaVersion(),
				"code", p.code(),
				"name", p.name(),
				"description", p.description(),
				"defaultSeed", p.defaultSeed(),
				"customers", p.customers(),
				"durationHours", p.durationHours(),
				"tickMinutes", p.tickMinutes(),
				"currency", p.currency(),
				"balanceSheet", map(
						"cashRatio", text(sheet.cashRatio()),
						"hqlaL1Ratio", text(sheet.hqlaL1Ratio()),
						"hqlaL2aRatio", text(sheet.hqlaL2aRatio()),
						"loansRatio", text(sheet.loansRatio())),
				"behaviour", map(
						"baseRatePerHour", text(b.baseRatePerHour()),
						"shocks", b.shocks().stream().map(s -> map(
								"atHour", s.atHour(),
								"peakPerHour", text(s.peakPerHour()),
								"decayHours", s.decayHours())).toList(),
						"contagionPerHour", text(b.contagionPerHour()),
						"contagionWindowHours", b.contagionWindowHours(),
						"uninsuredPenaltyPerHour", text(b.uninsuredPenaltyPerHour()),
						"segmentMultiplier", map(
								"RETAIL", text(b.segmentMultiplier().retail()),
								"SME", text(b.segmentMultiplier().sme()),
								"CORPORATE", text(b.segmentMultiplier().corporate())),
						"withdrawFraction", map(
								"min", text(b.withdrawFraction().min()),
								"max", text(b.withdrawFraction().max()))),
				"policy", map(
						"depositInsuranceCapMinor", policy.depositInsuranceCapMinor(),
						"centralBankFacility", map(
								"enabled", cb.enabled(),
								"penaltyRate", text(cb.penaltyRate()),
								"toggleAtHour", cb.toggleAtHour()),
						"withdrawalLimitPerDayMinor", policy.withdrawalLimitPerDayMinor(),
						"withdrawalGate", map(
								"closeAtHour", gate.closeAtHour(),
								"closeWhenLcrBelow", text(gate.closeWhenLcrBelow()),
								"reopenAfterHours", gate.reopenAfterHours()),
						"depositRateRaise", map(
								"atHour", raise.atHour(),
								"bps", raise.bps(),
								"reliefPerHourPerBp", text(raise.reliefPerHourPerBp()))));
	}

	private static String text(BigDecimal value) {
		return value == null ? null : value.setScale(Rates.SCALE).toPlainString();
	}

	private static Map<String, Object> map(Object... keysAndValues) {
		Map<String, Object> map = new TreeMap<>();
		for (int i = 0; i < keysAndValues.length; i += 2) {
			map.put((String) keysAndValues[i], keysAndValues[i + 1]);
		}
		return map;
	}
}
