package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * How meal size changes the carb response.
 *
 * <p>The v2.4 carb term is linear in quantity: 20 g and 150 g each raise glucose by the same amount
 * per gram. A randomised crossover trial fed 31 people standardised breakfasts of 20, 50, 100 and
 * 150 g on four consecutive days, each dosed at the eater's own insulin-to-carb ratio, and concluded
 * that the 20 g and 150 g meals need stronger ratios than the ones in between; the 150 g meal's
 * excursion was also lowest at 0 to 2 h and highest at 3.5 to 5 h, unlike every smaller meal
 * (Cordon et al., <i>Diabet Med</i> 2022, doi:10.1111/dme.14675).</p>
 *
 * <p>Both terms ship at 0, so nothing changes for anyone yet. These tests pin the shape against the
 * trial's four measured sizes, and pin the reason the timing term cannot be turned on by itself:
 * delaying a large meal's carbs under a matched dose predicts a hypoglycaemia the trial did not
 * see.</p>
 */
class EmpiricalTwinCarbSizeTest {

    private static final long ANCHOR = 1_700_000_000_000L;
    private static final double START_MMOL = 6.0;
    private static final double HYPO_MMOL = 3.9;

    private static final EmpiricalTwinParams LINEAR = EmpiricalTwinParams.defaults();

    @Test
    @DisplayName("the reference keeps the carb term linear in quantity")
    void theReferenceIsLinearInQuantity() {
        double riseFor50 = riseWithoutInsulin(50, LINEAR);
        double riseFor100 = riseWithoutInsulin(100, LINEAR);
        double riseFor150 = riseWithoutInsulin(150, LINEAR);

        assertThat(riseFor100).isEqualTo(2 * riseFor50, within(1e-12));
        assertThat(riseFor150).isEqualTo(3 * riseFor50, within(1e-12));
    }

    @Test
    @DisplayName("the size factor is exactly 1 everywhere while the magnitude term is off")
    void theSizeFactorIsNeutralWhileOff() {
        for (double grams : new double[]{0, 5, 20, 35, 50, 75, 100, 125, 150, 300}) {
            assertThat(EmpiricalTwinEngine.carbSizeFactor(grams, LINEAR))
                    .as("carbSizeFactor at %s g", grams)
                    .isEqualTo(1.0);
        }
    }

    @Test
    @DisplayName("the ramps run between the trial's measured meal sizes and stop there")
    void theRampsRunBetweenTheMeasuredSizes() {
        assertThat(EmpiricalTwinEngine.smallCarbExcess(50)).isEqualTo(0.0);
        assertThat(EmpiricalTwinEngine.smallCarbExcess(35)).isEqualTo(0.5, within(1e-12));
        assertThat(EmpiricalTwinEngine.smallCarbExcess(20)).isEqualTo(1.0);
        assertThat(EmpiricalTwinEngine.smallCarbExcess(5)).isEqualTo(1.0);

        assertThat(EmpiricalTwinEngine.largeCarbExcess(100)).isEqualTo(0.0);
        assertThat(EmpiricalTwinEngine.largeCarbExcess(125)).isEqualTo(0.5, within(1e-12));
        assertThat(EmpiricalTwinEngine.largeCarbExcess(150)).isEqualTo(1.0);
        assertThat(EmpiricalTwinEngine.largeCarbExcess(300)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("the middle of the range keeps its rise per gram, both ends gain")
    void bothEndsGainAndTheMiddleDoesNot() {
        EmpiricalTwinParams nonLinear = EmpiricalTwinParams.defaults().withCarbSizeMag(0.2);

        assertThat(EmpiricalTwinEngine.carbSizeFactor(50, nonLinear)).isEqualTo(1.0);
        assertThat(EmpiricalTwinEngine.carbSizeFactor(75, nonLinear)).isEqualTo(1.0);
        assertThat(EmpiricalTwinEngine.carbSizeFactor(100, nonLinear)).isEqualTo(1.0);

        assertThat(EmpiricalTwinEngine.carbSizeFactor(20, nonLinear)).isEqualTo(1.2, within(1e-12));
        assertThat(EmpiricalTwinEngine.carbSizeFactor(150, nonLinear)).isEqualTo(1.2, within(1e-12));
        assertThat(EmpiricalTwinEngine.carbSizeFactor(35, nonLinear)).isEqualTo(1.1, within(1e-12));
        assertThat(EmpiricalTwinEngine.carbSizeFactor(125, nonLinear)).isEqualTo(1.1, within(1e-12));
    }

    @Test
    @DisplayName("a meal size the log cannot supply is treated as the middle of the range")
    void anUnusableMealSizeIsNeutral() {
        EmpiricalTwinParams nonLinear = EmpiricalTwinParams.defaults().withCarbSizeMag(0.2);

        assertThat(EmpiricalTwinEngine.smallCarbExcess(Double.NaN)).isEqualTo(0.0);
        assertThat(EmpiricalTwinEngine.largeCarbExcess(Double.NaN)).isEqualTo(0.0);
        assertThat(EmpiricalTwinEngine.carbSizeFactor(Double.NaN, nonLinear)).isEqualTo(1.0);
        assertThat(EmpiricalTwinEngine.carbSizeFactor(Double.POSITIVE_INFINITY, nonLinear))
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("a slowed large meal arrives later, and a 100 g meal is untouched by it")
    void aSlowedLargeMealArrivesLater() {
        EmpiricalTwinParams slowed = EmpiricalTwinParams.defaults().withCarbSizeSlow(1.0);

        assertThat(riseWithoutInsulin(150, slowed, 60))
                .as("a slowed 150 g meal has delivered less by the first hour")
                .isLessThan(riseWithoutInsulin(150, LINEAR, 60));
        assertThat(riseWithoutInsulin(100, slowed))
                .as("100 g is the top of the band the trial found linear")
                .isEqualTo(riseWithoutInsulin(100, LINEAR), within(1e-12));
    }

    @Test
    @DisplayName("slowing a large meal on its own predicts a hypoglycaemia the trial did not see")
    void slowingAloneDrivesTheForecastLow() {
        double matchedDoseFloor = lowestWithMatchedDose(150, EmpiricalTwinParams.defaults());
        assertThat(matchedDoseFloor)
                .as("the v2.4 forecast for a matched 150 g breakfast stays in range")
                .isGreaterThan(HYPO_MMOL);

        double slowedFloor = lowestWithMatchedDose(150,
                EmpiricalTwinParams.defaults().withCarbSizeSlow(0.5));
        assertThat(slowedFloor)
                .as("half a stretch already takes it well under the hypoglycaemia threshold")
                .isLessThan(HYPO_MMOL);
        assertThat(slowedFloor).isEqualTo(2.66, within(0.01));
    }

    private static double riseWithoutInsulin(double grams, EmpiricalTwinParams p) {
        return riseWithoutInsulin(grams, p, EmpiricalTwinEngine.HORIZON_MIN);
    }

    /** How far the forecast has risen by {@code atMinute} for a meal with no insulin against it. */
    private static double riseWithoutInsulin(double grams, EmpiricalTwinParams p, int atMinute) {
        List<EmpiricalEvent> events = List.of(
                new EmpiricalEvent(EmpiricalEvent.Type.MEAL, ANCHOR, null, grams, 8, false, false, null));
        return at(EmpiricalTwinEngine.forecast(ANCHOR, flat(), events, p), atMinute) - START_MMOL;
    }

    /** The lowest point of a forecast for a meal dosed at this user's own breakfast ratio. */
    private static double lowestWithMatchedDose(double grams, EmpiricalTwinParams p) {
        List<EmpiricalEvent> events = List.of(
                new EmpiricalEvent(EmpiricalEvent.Type.MEAL, ANCHOR, null, grams, 8, false, false, null),
                new EmpiricalEvent(EmpiricalEvent.Type.INSULIN, ANCHOR, null,
                        grams / p.crBreakfast(), 8, null, null, null));
        return EmpiricalTwinEngine.forecast(ANCHOR, flat(), events, p).stream()
                .mapToDouble(EmpiricalTwinEngine.Point::mmol).min().orElseThrow();
    }

    private static double at(List<EmpiricalTwinEngine.Point> path, int minute) {
        return path.stream().filter(pt -> pt.minute() == minute).findFirst().orElseThrow().mmol();
    }

    private static List<Reading> flat() {
        List<Reading> readings = new ArrayList<>();
        for (int i = 6; i >= 0; i--) readings.add(new Reading(ANCHOR - i * 5 * 60_000L, START_MMOL));
        return readings;
    }
}
