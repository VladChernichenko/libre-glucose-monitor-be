package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The CGM trend the empirical twin carries: the part of the measured rate of change that its
 * logged events do not explain, faded out over {@link EmpiricalTwinParams#LIVE_TREND_DECAY_MIN}.
 *
 * <p>Without it the twin steps forward from the single CGM value at the anchor, so a fall with
 * nothing logged reads flat - the gap these tests pin down. The v2.4 reference forecast must stay
 * exactly as it was whenever the carry is off or the trend is unknown, because
 * {@code EmpiricalTwinGoldenTest} holds the engine to {@code twin-reference.js}, which has no such
 * term.</p>
 */
class EmpiricalTwinTrendTest {

    private static final long ANCHOR = 1_700_000_000_000L;
    private static final double START_MMOL = 8.0;

    private static final EmpiricalTwinParams CARRY_OFF = EmpiricalTwinParams.defaults();
    private static final EmpiricalTwinParams CARRY_ON =
            EmpiricalTwinParams.defaults().withTrendDecayMin(EmpiricalTwinParams.LIVE_TREND_DECAY_MIN);

    private static List<Reading> cgmAt(double mmol) {
        return List.of(new Reading(ANCHOR, mmol));
    }

    /** Forecast glucose at {@code minute} on a path that starts at the anchor and steps by 5 min. */
    private static double at(List<EmpiricalTwinEngine.Point> path, int minute) {
        return path.get(minute / EmpiricalTwinEngine.STEP_MIN).mmol();
    }

    private static List<EmpiricalTwinEngine.Point> forecast(List<EmpiricalEvent> events,
                                                            EmpiricalTwinParams params,
                                                            double trendMmolPerMin) {
        return EmpiricalTwinEngine.forecast(ANCHOR, cgmAt(START_MMOL), events, params,
                EmpiricalTwinEngine.HORIZON_MIN, trendMmolPerMin);
    }

    /** A 60 g meal logged at the anchor, at 13:00 local (the lunch carb ratio). */
    private static List<EmpiricalEvent> meal() {
        return List.of(new EmpiricalEvent(EmpiricalEvent.Type.MEAL, ANCHOR, null, 60, 13.0, null, null, null));
    }

    @Test
    @DisplayName("default params carry no trend - the v2.4 reference forecast")
    void defaultsCarryNoTrend() {
        assertThat(CARRY_OFF.trendDecayMin()).isZero();
        assertThat(CARRY_ON.trendDecayMin()).isEqualTo(EmpiricalTwinParams.LIVE_TREND_DECAY_MIN);
    }

    @Test
    @DisplayName("the forecast is untouched whenever the carry is off or the trend is unknown")
    void offOrUnknownLeavesTheReferenceForecastExactlyAsItWas() {
        List<EmpiricalTwinEngine.Point> reference =
                EmpiricalTwinEngine.forecast(ANCHOR, cgmAt(START_MMOL), meal(), CARRY_OFF,
                        EmpiricalTwinEngine.HORIZON_MIN);

        assertThat(forecast(meal(), CARRY_OFF, Double.NaN))
                .as("carry off, trend unknown").isEqualTo(reference);
        assertThat(forecast(meal(), CARRY_OFF, -0.10))
                .as("carry off, a clear fall measured - still ignored").isEqualTo(reference);
        assertThat(forecast(meal(), CARRY_ON, Double.NaN))
                .as("carry on, but no trend to carry").isEqualTo(reference);
    }

    @Test
    @DisplayName("falling with nothing logged - the forecast falls instead of reading flat")
    void aFallWithNothingLoggedIsCarried() {
        List<EmpiricalTwinEngine.Point> flat = forecast(List.of(), CARRY_OFF, -0.10);
        List<EmpiricalTwinEngine.Point> falling = forecast(List.of(), CARRY_ON, -0.10);

        assertThat(at(flat, 60)).as("the old behaviour: a flat line through a fall")
                .isEqualTo(START_MMOL, within(1e-9));
        // 0.10 mmol/L per min, faded linearly to 0 at 60 min: 0.10 x 60 / 2 = 3.0 mmol/L.
        assertThat(at(falling, 60)).as("the whole carried fall lands within the hour")
                .isEqualTo(START_MMOL - 3.0, within(1e-9));
        assertThat(at(falling, 30)).as("most of it inside the first half hour")
                .isLessThan(START_MMOL - 1.5);
        assertThat(at(falling, 240)).as("past the fade the carry adds nothing more")
                .isEqualTo(at(falling, 60), within(1e-9));
    }

    @Test
    @DisplayName("a rise after a hypo treatment is carried too, not flattened")
    void aRiseIsCarriedAsWellAsAFall() {
        List<EmpiricalTwinEngine.Point> rising =
                EmpiricalTwinEngine.forecast(ANCHOR, cgmAt(3.6), List.of(), CARRY_ON,
                        EmpiricalTwinEngine.HORIZON_MIN, 0.08);

        assertThat(at(rising, 60)).isEqualTo(3.6 + 0.08 * 30, within(1e-9));
    }

    @Test
    @DisplayName("a rise the logged meal already explains is not counted twice")
    void aTrendTheEventsExplainAddsNothing() {
        List<EmpiricalTwinEngine.Point> withoutTrend = forecast(meal(), CARRY_OFF, Double.NaN);
        double modelSlope = (at(withoutTrend, EmpiricalTwinEngine.SLOPE_WINDOW_MIN) - at(withoutTrend, 0))
                / EmpiricalTwinEngine.SLOPE_WINDOW_MIN;
        assertThat(modelSlope).as("the meal alone already has glucose rising").isPositive();

        List<EmpiricalTwinEngine.Point> withTrend = forecast(meal(), CARRY_ON, modelSlope);

        assertThat(withTrend).as("measured rate equals the modelled one - nothing unexplained")
                .isEqualTo(withoutTrend);
    }

    @Test
    @DisplayName("an under-counted meal - only the unexplained part of the rise is carried")
    void onlyTheUnexplainedPartIsCarried() {
        List<EmpiricalTwinEngine.Point> modelled = forecast(meal(), CARRY_OFF, Double.NaN);
        double modelSlope = (at(modelled, EmpiricalTwinEngine.SLOPE_WINDOW_MIN) - at(modelled, 0))
                / EmpiricalTwinEngine.SLOPE_WINDOW_MIN;

        List<EmpiricalTwinEngine.Point> faster = forecast(meal(), CARRY_ON, modelSlope + 0.05);

        assertThat(at(faster, 60) - at(modelled, 60))
                .as("0.05 mmol/L per min unexplained, over the 60-min fade")
                .isEqualTo(0.05 * 30, within(1e-9));
    }

    @Test
    @DisplayName("a trend beyond the physiological ceiling is clamped, not taken at face value")
    void anImplausibleTrendIsClamped() {
        List<EmpiricalTwinEngine.Point> steep = forecast(List.of(), CARRY_ON, -0.40);

        double ceiling = EmpiricalTwinEngine.MAX_TREND_DEVIATION_MMOL_PER_MIN;
        assertThat(at(steep, 60)).isEqualTo(START_MMOL - ceiling * 30, within(1e-9));
    }

    @Test
    @DisplayName("the deviation is the measured rate less the model's own, both clamped")
    void deviationIsTheUnexplainedRate() {
        double ceiling = EmpiricalTwinEngine.MAX_TREND_DEVIATION_MMOL_PER_MIN;

        assertThat(EmpiricalTwinEngine.trendDeviation(-0.03, -0.01))
                .as("a fall the events only partly explain").isEqualTo(-0.02, within(1e-9));
        assertThat(EmpiricalTwinEngine.trendDeviation(0.05, 0.05))
                .as("fully explained").isZero();
        assertThat(EmpiricalTwinEngine.trendDeviation(-0.40, 0.0))
                .as("the measured rate is clamped first").isEqualTo(-ceiling, within(1e-9));
        assertThat(EmpiricalTwinEngine.trendDeviation(0.10, -0.30))
                .as("the difference is clamped too").isEqualTo(ceiling, within(1e-9));
        assertThat(EmpiricalTwinEngine.trendDeviation(Double.NaN, 0.0))
                .as("an unknown trend carries nothing").isZero();
        assertThat(EmpiricalTwinEngine.trendDeviation(0.0, Double.NaN)).isZero();
    }

    @Test
    @DisplayName("no CGM value to start from - still no forecast")
    void noReadingStillGivesNoForecast() {
        assertThat(EmpiricalTwinEngine.forecast(ANCHOR, List.of(), List.of(), CARRY_ON,
                EmpiricalTwinEngine.HORIZON_MIN, -0.10)).isEmpty();
    }
}
