package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The glucose a fatty meal carries beyond its carbs.
 *
 * <p>In the v2.4 model fat is a delay and nothing else: a fatty meal sends 30% of its carbs onto the
 * 90-minute curve, so a pizza's forecast ends at the same place as a lean meal with the same carbs.
 * The literature's predominant finding for dietary fat is late postprandial hyperglycaemia and a
 * larger insulin requirement, so the extra now arrives on the slow curve. These tests hold the
 * reference at no extra glucose, and hold the new term to the weight of fat rather than the flag.</p>
 */
class EmpiricalTwinFatMagnitudeTest {

    private static final long ANCHOR = 1_700_000_000_000L;
    private static final double START_MMOL = 6.0;
    private static final double CARBS_G = 60;
    private static final double FAT_G = 25;

    private static final EmpiricalTwinParams FAT_AS_DELAY = EmpiricalTwinParams.defaults();
    private static final EmpiricalTwinParams FAT_CARRIES_GLUCOSE =
            EmpiricalTwinParams.defaults().withFatCarbEquiv(EmpiricalTwinParams.LIVE_FAT_CARB_EQUIV);

    /** A fatty meal at the anchor, at 19:00 local (the dinner carb ratio). */
    private static List<EmpiricalEvent> fattyMeal(Double fatGrams) {
        return List.of(new EmpiricalEvent(EmpiricalEvent.Type.MEAL, ANCHOR, null, CARBS_G, 19.0,
                true, null, null, fatGrams));
    }

    /** The same carbs with no fatty flag and no fat recorded. */
    private static List<EmpiricalEvent> leanMeal() {
        return List.of(new EmpiricalEvent(EmpiricalEvent.Type.MEAL, ANCHOR, null, CARBS_G, 19.0,
                null, null, null));
    }

    private static List<EmpiricalTwinEngine.Point> forecast(List<EmpiricalEvent> events,
                                                            EmpiricalTwinParams params) {
        return EmpiricalTwinEngine.forecast(ANCHOR, List.of(new Reading(ANCHOR, START_MMOL)),
                events, params, EmpiricalTwinEngine.HORIZON_MIN);
    }

    private static double at(List<EmpiricalTwinEngine.Point> path, int minute) {
        return path.get(minute / EmpiricalTwinEngine.STEP_MIN).mmol();
    }

    @Test
    @DisplayName("the reference delays and nothing more - a pizza never gets above a lean meal")
    void theReferenceIsADelayOnly() {
        assertThat(FAT_AS_DELAY.fatCarbEquiv()).isZero();

        List<EmpiricalTwinEngine.Point> fatty = forecast(fattyMeal(FAT_G), FAT_AS_DELAY);
        List<EmpiricalTwinEngine.Point> lean = forecast(leanMeal(), FAT_AS_DELAY);
        for (int i = 0; i < fatty.size(); i++) {
            assertThat(fatty.get(i).mmol())
                    .as("at +%d min the fatty meal is only behind, never above", fatty.get(i).minute())
                    .isLessThanOrEqualTo(lean.get(i).mmol() + 1e-9);
        }
        // The slow curve is still catching up at +4 h, which is why the two do not quite meet there.
        assertThat(at(lean, EmpiricalTwinEngine.HORIZON_MIN) - at(fatty, EmpiricalTwinEngine.HORIZON_MIN))
                .as("behind by the part of the slow share still absorbing").isPositive();
    }

    @Test
    @DisplayName("with the term on, a fatty meal ends higher than the same carbs without the fat")
    void aFattyMealEndsHigher() {
        double fatty = at(forecast(fattyMeal(FAT_G), FAT_CARRIES_GLUCOSE), EmpiricalTwinEngine.HORIZON_MIN);
        double delayOnly = at(forecast(fattyMeal(FAT_G), FAT_AS_DELAY), EmpiricalTwinEngine.HORIZON_MIN);

        assertThat(fatty).isGreaterThan(delayOnly);
        // 25 g of fat at 0.2 is 5 g of carb equivalent, priced at the dinner ratio.
        double expectedExtraMgdl = FAT_G * EmpiricalTwinParams.LIVE_FAT_CARB_EQUIV
                * FAT_AS_DELAY.isf() / FAT_AS_DELAY.crDinner();
        // On the 90-minute curve about three quarters of it has absorbed by +4 h; the rest of the
        // late rise falls outside the twin's horizon, which is where Pankowska measured it too.
        assertThat((fatty - delayOnly) * EmpiricalTwinEngine.MGDL_PER_MMOL)
                .as("about three quarters of the 5 g of carb equivalent, by +4 h")
                .isGreaterThan(expectedExtraMgdl * 0.7)
                .isLessThan(expectedExtraMgdl * 0.8);
    }

    @Test
    @DisplayName("the extra arrives late, where the measured hyperglycaemia is")
    void theExtraArrivesLate() {
        double earlyGap = at(forecast(fattyMeal(FAT_G), FAT_CARRIES_GLUCOSE), 30)
                - at(forecast(fattyMeal(FAT_G), FAT_AS_DELAY), 30);
        double lateGap = at(forecast(fattyMeal(FAT_G), FAT_CARRIES_GLUCOSE), 240)
                - at(forecast(fattyMeal(FAT_G), FAT_AS_DELAY), 240);

        assertThat(earlyGap).as("the slow curve has barely started at +30 min").isLessThan(lateGap / 4);
        assertThat(lateGap).isPositive();
    }

    @Test
    @DisplayName("it takes the weight of fat, not the fatty flag")
    void itTakesTheWeightOfFatNotTheFlag() {
        assertThat(forecast(fattyMeal(null), FAT_CARRIES_GLUCOSE))
                .as("a meal flagged fatty but with no weight recorded carries no extra glucose")
                .isEqualTo(forecast(fattyMeal(null), FAT_AS_DELAY));
        assertThat(forecast(fattyMeal(0.0), FAT_CARRIES_GLUCOSE))
                .as("nor does one recorded with no fat in it")
                .isEqualTo(forecast(fattyMeal(0.0), FAT_AS_DELAY));
        assertThat(EmpiricalTwinEngine.fatCarbEquivalent(fattyMeal(FAT_G).get(0), FAT_CARRIES_GLUCOSE))
                .isEqualTo(FAT_G * EmpiricalTwinParams.LIVE_FAT_CARB_EQUIV, within(1e-9));
        assertThat(EmpiricalTwinEngine.fatCarbEquivalent(fattyMeal(Double.NaN).get(0), FAT_CARRIES_GLUCOSE))
                .as("an unusable weight carries nothing").isZero();
    }

    @Test
    @DisplayName("the eight-argument constructor still means no fat recorded")
    void theShortConstructorRecordsNoFat() {
        EmpiricalEvent legacy = new EmpiricalEvent(EmpiricalEvent.Type.MEAL, ANCHOR, null,
                CARBS_G, 19.0, true, null, null);

        assertThat(legacy.fatGrams()).isNull();
        assertThat(EmpiricalTwinEngine.fatCarbEquivalent(legacy, FAT_CARRIES_GLUCOSE)).isZero();
    }

    @Test
    @DisplayName("an unusable coefficient keeps the one in force")
    void anUnusableCoefficientIsIgnored() {
        assertThat(FAT_CARRIES_GLUCOSE.withFatCarbEquiv(Double.NaN)).isEqualTo(FAT_CARRIES_GLUCOSE);
        assertThat(FAT_CARRIES_GLUCOSE.withFatCarbEquiv(-1)).isEqualTo(FAT_CARRIES_GLUCOSE);
        assertThat(FAT_CARRIES_GLUCOSE.withFatCarbEquiv(0).fatCarbEquiv())
                .as("zero is a real setting - it switches the term off").isZero();
    }
}
