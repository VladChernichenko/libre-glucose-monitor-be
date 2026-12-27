package che.glucosemonitorbe.forecast;

import che.glucosemonitorbe.forecast.ForecastReliability.Inputs;
import che.glucosemonitorbe.forecast.ForecastReliability.Reason;
import che.glucosemonitorbe.forecast.ForecastReliability.Thresholds;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class ForecastReliabilityTest {

    private static final Thresholds T = Thresholds.defaults();

    /** Nothing logged, nothing on board, no recent low, one engine. */
    private static Inputs idle(Double trend, double current) {
        return new Inputs(trend, current, null, false, false, 0, 0, 8.0, null);
    }

    private static ForecastReliability assess(Inputs in) {
        return ForecastReliability.assess(in, T);
    }

    @Test
    void dec25Dashboard_risingFastOutOfALowWithNothingLogged_isHidden() {
        // 9.1 mmol/L, double arrow up, nadir ~4.3 within the last hour, COB 0 g, IOB 0 U, no notes.
        ForecastReliability r = assess(new Inputs(0.100, 9.1, 4.3, false, false, 0, 0, 12.3, null));
        assertThat(r.shown()).isFalse();
        assertThat(r.score()).isEqualTo(0.0);
        assertThat(r.reasons()).containsExactly(Reason.UNEXPLAINED_CHANGE, Reason.REBOUND_AFTER_LOW);
    }

    @Test
    void phoneArrows_fortyFiveUpShown_singleUpHidden_doubleUpHidden() {
        assertThat(assess(idle(0.033, 7.0)).shown()).isTrue();
        assertThat(assess(idle(0.033, 7.0)).reasons()).isEmpty();

        ForecastReliability single = assess(idle(0.067, 7.0));
        assertThat(single.shown()).isFalse();
        assertThat(single.score()).isCloseTo(0.46, within(0.001));
        assertThat(single.reasons()).containsExactly(Reason.UNEXPLAINED_CHANGE);

        assertThat(assess(idle(0.100, 7.0)).score()).isEqualTo(0.0);
    }

    @Test
    void fastFallWithNothingLogged_isHiddenToo() {
        ForecastReliability r = assess(idle(-0.100, 7.0));
        assertThat(r.shown()).isFalse();
        assertThat(r.reasons()).containsExactly(Reason.UNEXPLAINED_CHANGE);
    }

    @Test
    void steadyGlucoseWithNothingLogged_isShown() {
        ForecastReliability r = assess(idle(0.0, 7.0));
        assertThat(r.shown()).isTrue();
        assertThat(r.score()).isEqualTo(1.0);
        assertThat(r.reasons()).isEmpty();
    }

    @Test
    void fastRiseAfterALoggedMeal_isExplained() {
        Inputs meal = new Inputs(0.100, 9.0, null, true, true, 40, 4.0, 10.0, null);
        assertThat(assess(meal).shown()).isTrue();
    }

    @Test
    void insulinOrCarbsStillOnBoard_countAsActing_evenWithNoNoteInTheLookback() {
        assertThat(assess(new Inputs(0.100, 9.0, null, false, false, 0, 0.5, 9.0, null)).shown()).isTrue();
        assertThat(assess(new Inputs(0.100, 9.0, null, false, false, 6.0, 0, 9.0, null)).shown()).isTrue();
        // Just under the idle limits: nothing is acting.
        assertThat(assess(new Inputs(0.100, 9.0, null, false, false, 4.9, 0.29, 9.0, null)).shown()).isFalse();
    }

    @Test
    void unknownTrend_neverHidesOnItsOwn() {
        assertThat(assess(idle(null, 7.0)).shown()).isTrue();
        assertThat(assess(idle(Double.NaN, 7.0)).shown()).isTrue();
    }

    @Test
    void reboundOutOfALow_withoutCarbsLogged_isHidden_evenOnceTheRiseSlows() {
        ForecastReliability r = assess(new Inputs(0.0, 8.0, 4.0, false, false, 0, 0, 8.0, null));
        assertThat(r.shown()).isFalse();
        assertThat(r.reasons()).containsExactly(Reason.REBOUND_AFTER_LOW);
    }

    @Test
    void reboundOutOfALow_withRescueCarbsLogged_isShown() {
        assertThat(assess(new Inputs(0.0, 8.0, 4.0, false, true, 0, 0, 8.0, null)).shown()).isTrue();
    }

    @Test
    void reboundRamp_twoMmolRiseIsTheBoundary() {
        // 1 - (rise - 1.0) / (3.0 - 1.0): a 2.0 rise scores exactly 0.5 and still shows.
        assertThat(assess(new Inputs(0.0, 6.0, 4.0, false, false, 0, 0, 6.0, null)).score()).isEqualTo(0.5);
        assertThat(assess(new Inputs(0.0, 6.0, 4.0, false, false, 0, 0, 6.0, null)).shown()).isTrue();
        assertThat(assess(new Inputs(0.0, 6.4, 4.0, false, false, 0, 0, 6.4, null)).shown()).isFalse();
    }

    @Test
    void lowestReadingAtOrAboveTheLowLine_isNotARebound() {
        assertThat(assess(new Inputs(0.0, 9.0, 4.5, false, false, 0, 0, 9.0, null)).reasons()).isEmpty();
    }

    @Test
    void enginesFarApart_isHidden_onlyWhenTheSecondEngineRan() {
        ForecastReliability apart = assess(new Inputs(0.0, 7.0, null, true, false, 20, 2, 8.0, 11.5));
        assertThat(apart.shown()).isFalse();
        assertThat(apart.score()).isEqualTo(0.25);
        assertThat(apart.reasons()).containsExactly(Reason.MODELS_DISAGREE);

        assertThat(assess(new Inputs(0.0, 7.0, null, true, false, 20, 2, 8.0, 9.5)).shown()).isTrue();
        assertThat(assess(new Inputs(0.0, 7.0, null, true, false, 20, 2, 8.0, null)).reasons()).isEmpty();
    }

    @Test
    void reasonsAreWorstFirst() {
        // Rebound 2.4 rise -> 0.3; single arrow idle -> 0.46.
        ForecastReliability r = assess(new Inputs(0.067, 6.4, 4.0, false, false, 0, 0, 7.0, null));
        assertThat(r.reasons()).containsExactly(Reason.REBOUND_AFTER_LOW, Reason.UNEXPLAINED_CHANGE);
        assertThat(r.score()).isEqualTo(0.3);
    }

    @Test
    void minScoreZero_showsEverything() {
        Thresholds open = new Thresholds(0, 0.04, 0.09, 5, 0.3, 4.5, 1, 3, 2, 4);
        ForecastReliability r = ForecastReliability.assess(new Inputs(0.1, 9.1, 4.3, false, false, 0, 0, 12.3, null), open);
        assertThat(r.shown()).isTrue();
        assertThat(r.reasons()).isNotEmpty();
    }

    @Test
    void ramp() {
        assertThat(ForecastReliability.ramp(0.04, 0.04, 0.09)).isEqualTo(0.0);
        assertThat(ForecastReliability.ramp(0.09, 0.04, 0.09)).isEqualTo(1.0);
        assertThat(ForecastReliability.ramp(0.065, 0.04, 0.09)).isCloseTo(0.5, within(1e-9));
        // A degenerate ramp is a step at its full value.
        assertThat(ForecastReliability.ramp(1.0, 2.0, 2.0)).isEqualTo(0.0);
        assertThat(ForecastReliability.ramp(2.0, 2.0, 2.0)).isEqualTo(1.0);
    }

    // -- learning: too few of the user's meals forecast right ---------------------------------------

    private static Inputs steadyWithGoodMeals(Integer checks) {
        return new Inputs(0.0, 7.0, null, true, false, 20, 1.0, 8.0, null, checks);
    }

    @Test
    void newUserWithTwoGoodMeals_isHidden_evenWhenEverythingElseLooksFine() {
        ForecastReliability r = assess(steadyWithGoodMeals(2));
        assertThat(r.shown()).isFalse();
        assertThat(r.score()).isEqualTo(0.0);
        assertThat(r.reasons()).containsExactly(Reason.LEARNING);
    }

    @Test
    void learningGate_opensAtExactlyTenGoodMeals() {
        assertThat(assess(steadyWithGoodMeals(9)).shown()).isFalse();
        assertThat(assess(steadyWithGoodMeals(10)).shown()).isTrue();
        assertThat(assess(steadyWithGoodMeals(10)).reasons()).isEmpty();
    }

    @Test
    void unknownMealCount_orGateOff_neverHides() {
        assertThat(assess(steadyWithGoodMeals(null)).shown()).isTrue();
        Thresholds off = new Thresholds(0.5, 0.04, 0.09, 5, 0.3, 4.5, 1, 3, 2, 4, 0);
        assertThat(ForecastReliability.assess(steadyWithGoodMeals(0), off).shown()).isTrue();
    }

    @Test
    void learningListedBesideOtherReasons() {
        ForecastReliability r = assess(new Inputs(0.100, 9.1, 4.3, false, false, 0, 0, 12.3, null, 2));
        assertThat(r.reasons()).containsExactlyInAnyOrder(
                Reason.UNEXPLAINED_CHANGE, Reason.REBOUND_AFTER_LOW, Reason.LEARNING);
    }

    @Test
    void verdictCarriesTheLearningProgress() {
        ForecastReliability r = assess(steadyWithGoodMeals(3));
        assertThat(r.goodMeals()).isEqualTo(3);
        assertThat(r.goodMealsNeeded()).isEqualTo(10);
    }

    @Test
    void noProgress_whenTheCountIsUnknown() {
        ForecastReliability r = assess(steadyWithGoodMeals(null));
        assertThat(r.goodMeals()).isNull();
        assertThat(r.goodMealsNeeded()).isNull();
    }
}
