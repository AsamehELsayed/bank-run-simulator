package com.bankrun.simulation.internal.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.simulation.internal.scenario.ScenarioJson;
import com.bankrun.simulation.internal.scenario.ScenarioParams;
import org.junit.jupiter.api.Test;

/** The binding hand vectors of M3 plan D7 on the SVB-like starting values of D11. */
class BehaviourModelTests {

    private static final long INSURED = 1_000_000L;
    private static final long UNINSURED = 500_000_000L;

    private static final String NO_RAISE = "{\"atHour\":null,\"bps\":0,\"reliefPerHourPerBp\":\"0.000002\"}";
    private static final String RAISE_50 = "{\"atHour\":0,\"bps\":50,\"reliefPerHourPerBp\":\"0.000002\"}";

    private static String svbLike(int atHour, String raise) {
        return """
                {"schemaVersion":1,"code":"SVB_LIKE","name":"SVB-like run","defaultSeed":42,"customers":100000,
                 "durationHours":48,"tickMinutes":5,"currency":"USD",
                 "balanceSheet":{"cashRatio":"0.050000","hqlaL1Ratio":"0.050000","hqlaL2aRatio":"0.100000",
                   "loansRatio":"0.880000"},
                 "behaviour":{"baseRatePerHour":"0.000020",
                   "shocks":[{"atHour":%d,"peakPerHour":"0.010000","decayHours":24}],
                   "contagionPerHour":"0.050000","contagionWindowHours":6,"uninsuredPenaltyPerHour":"0.002000",
                   "segmentMultiplier":{"RETAIL":"1.000000","SME":"1.500000","CORPORATE":"3.000000"},
                   "withdrawFraction":{"min":"0.500000","max":"1.000000"}},
                 "policy":{"depositInsuranceCapMinor":25000000,
                   "centralBankFacility":{"enabled":false,"penaltyRate":"0.010000","toggleAtHour":null},
                   "withdrawalLimitPerDayMinor":null,
                   "withdrawalGate":{"closeAtHour":null,"closeWhenLcrBelow":null,"reopenAfterHours":null},
                   "depositRateRaise":%s}}
                """.formatted(atHour, raise);
    }

    private static CompiledBehaviour compile(int atHour, String raise, int tickMinutes) {
        ScenarioParams params = ScenarioJson.parse(svbLike(atHour, raise));
        return CompiledBehaviour.compile(params, tickMinutes);
    }

    @Test
    void constantsForFiveMinuteTicks() {
        CompiledBehaviour c = compile(0, NO_RAISE, 5);

        assertThat(c.tickSeconds()).isEqualTo(300);
        assertThat(c.base()).isEqualTo(1_666);
        assertThat(c.shocks()).containsExactly(new CompiledBehaviour.Shock(0, 833_333, 288));
        assertThat(c.contagion()).isEqualTo(4_166_666);
        assertThat(c.contagionWindowTicks()).isEqualTo(72);
        assertThat(c.uninsured()).isEqualTo(166_666);
        assertThat(c.multiplierMicro(Segment.RETAIL)).isEqualTo(1_000_000);
        assertThat(c.multiplierMicro(Segment.SME)).isEqualTo(1_500_000);
        assertThat(c.multiplierMicro(Segment.CORPORATE)).isEqualTo(3_000_000);
        assertThat(c.minFractionMicro()).isEqualTo(500_000);
        assertThat(c.maxFractionMicro()).isEqualTo(1_000_000);
        assertThat(c.relief()).isZero();
        assertThat(c.raiseTick()).isEqualTo(Integer.MAX_VALUE);
        assertThat(c.insuranceCapMinor()).isEqualTo(25_000_000);
        assertThat(c.dailyLimitMinor()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void constantsForOneMinuteTicks() {
        CompiledBehaviour c = compile(3, RAISE_50, 1);

        assertThat(c.base()).isEqualTo(333);
        assertThat(c.shocks()).containsExactly(new CompiledBehaviour.Shock(180, 166_666, 1_440));
        assertThat(c.contagion()).isEqualTo(833_333);
        assertThat(c.contagionWindowTicks()).isEqualTo(360);
        assertThat(c.uninsured()).isEqualTo(33_333);
        assertThat(c.relief()).isEqualTo(1_666);
    }

    @Test
    void constantsForFifteenMinuteTicks() {
        CompiledBehaviour c = compile(3, RAISE_50, 15);

        assertThat(c.base()).isEqualTo(5_000);
        assertThat(c.shocks()).containsExactly(new CompiledBehaviour.Shock(12, 2_500_000, 96));
        assertThat(c.contagion()).isEqualTo(12_500_000);
        assertThat(c.contagionWindowTicks()).isEqualTo(24);
        assertThat(c.uninsured()).isEqualTo(500_000);
        assertThat(c.relief()).isEqualTo(25_000);
    }

    @Test
    void v1RetailInsuredAtTheShockStart() {
        CompiledBehaviour c = compile(0, NO_RAISE, 5);

        assertThat(BehaviourModel.probability(c, 0, 0, Segment.RETAIL, 5, INSURED)).isEqualTo(834_999);
    }

    @Test
    void v2CorporateUninsuredWithContagion() {
        CompiledBehaviour c = compile(0, NO_RAISE, 5);

        assertThat(BehaviourModel.shock(c, 72)).isEqualTo(624_999);
        assertThat(BehaviourModel.contagion(c, 50_000)).isEqualTo(208_333);
        assertThat(BehaviourModel.probability(c, 72, 50_000, Segment.CORPORATE, 20, UNINSURED))
                .isEqualTo(3_626_659);
    }

    @Test
    void v3DepositRateRaiseRelieves() {
        CompiledBehaviour c = compile(0, RAISE_50, 5);

        assertThat(c.relief()).isEqualTo(8_333);
        assertThat(BehaviourModel.probability(c, 72, 50_000, Segment.CORPORATE, 20, UNINSURED))
                .isEqualTo(3_618_326);
    }

    @Test
    void v4NoShockBeforeItStartsOrAfterItDecayed() {
        CompiledBehaviour c = compile(6, NO_RAISE, 5);

        assertThat(BehaviourModel.shock(c, 71)).isZero();
        assertThat(BehaviourModel.shock(c, 72)).isEqualTo(833_333);
        assertThat(BehaviourModel.shock(c, 72 + 287)).isEqualTo(2_893);
        assertThat(BehaviourModel.shock(c, 72 + 288)).isZero();
    }

    @Test
    void v5ProbabilityIsCappedAtOne() {
        CompiledBehaviour c = compile(0, NO_RAISE, 5);

        // a share far above 1 drives the inner value past 1e9
        assertThat(BehaviourModel.probability(c, 0, 1_000_000_000L, Segment.CORPORATE, 50, UNINSURED))
                .isEqualTo(1_000_000_000L);
    }

    @Test
    void insuranceCapIsExclusive() {
        CompiledBehaviour c = compile(0, NO_RAISE, 5);

        long atCap = BehaviourModel.probability(c, 0, 0, Segment.RETAIL, 5, 25_000_000);
        long aboveCap = BehaviourModel.probability(c, 0, 0, Segment.RETAIL, 5, 25_000_001);

        assertThat(aboveCap - atCap).isEqualTo(166_666);
    }

    @Test
    void shareIsFlooredPartsPerMillion() {
        assertThat(BehaviourModel.sharePpm(0, 3)).isZero();
        assertThat(BehaviourModel.sharePpm(1, 3)).isEqualTo(333_333);
        assertThat(BehaviourModel.sharePpm(2_000_000_000_000_000L, 2_000_000_000_000_000L)).isEqualTo(1_000_000);
    }

    @Test
    void amountVectors() {
        assertThat(BehaviourModel.amount(500_000_000, 750_000)).isEqualTo(375_000_000);
        assertThat(BehaviourModel.amount(1, 1)).isEqualTo(1);
        assertThat(BehaviourModel.amount(7, 1_000_000)).isEqualTo(7);
        assertThat(BehaviourModel.amount(0, 500_000)).isZero();
    }
}
