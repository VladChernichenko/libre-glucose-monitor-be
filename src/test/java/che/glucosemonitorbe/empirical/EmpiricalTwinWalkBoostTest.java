package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The insulin boost while walking, which the v2.4 model forces to 1 and so switches off.
 *
 * <p>It is the only walk term that scales with insulin on board, which is what makes a walk after a
 * meal lower glucose far more than the same walk fasted. These tests pin both halves of that: a
 * fasted walk is unchanged by the boost, and a walk with a dose on board falls further.</p>
 */
class EmpiricalTwinWalkBoostTest {

    private static final long ANCHOR = 1_700_000_000_000L;
    private static final double START_MMOL = 9.0;

    private static final EmpiricalTwinParams BOOST_OFF = EmpiricalTwinParams.defaults();
    private static final EmpiricalTwinParams BOOST_ON =
            EmpiricalTwinParams.defaults().withWalkBoost(EmpiricalTwinParams.LIVE_WALK_BOOST);

    /** A walk from the anchor lasting {@code minutes}. */
    private static EmpiricalEvent walk(int minutes) {
        return new EmpiricalEvent(EmpiricalEvent.Type.WALK, ANCHOR, ANCHOR + minutes * 60_000L,
                0, 12.0, null, null, null);
    }

    /** A rapid dose of {@code units} at the anchor. */
    private static EmpiricalEvent dose(double units) {
        return new EmpiricalEvent(EmpiricalEvent.Type.INSULIN, ANCHOR, null, units, 12.0, null, null, null);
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
    @DisplayName("the reference still switches the boost off")
    void theReferenceSwitchesTheBoostOff() {
        assertThat(BOOST_OFF.walkBoost()).isEqualTo(1);
        assertThat(BOOST_ON.walkBoost()).isEqualTo(EmpiricalTwinParams.LIVE_WALK_BOOST);
        assertThat(BOOST_ON.walkDrop())
                .as("walkDrop is left exactly as it was fitted")
                .isEqualTo(BOOST_OFF.walkDrop());
    }

    @Test
    @DisplayName("a walk with no insulin on board is unchanged - the boost has nothing to act on")
    void aFastedWalkIsUnchanged() {
        assertThat(forecast(List.of(walk(30)), BOOST_ON))
                .isEqualTo(forecast(List.of(walk(30)), BOOST_OFF));
    }

    @Test
    @DisplayName("a walk after a dose falls further, by the boost's share of the insulin acting")
    void aWalkAfterADoseFallsFurther() {
        List<EmpiricalEvent> walkAndDose = List.of(dose(4), walk(30));

        double withBoost = at(forecast(walkAndDose, BOOST_ON), 30);
        double withoutBoost = at(forecast(walkAndDose, BOOST_OFF), 30);
        double insulinAlone = START_MMOL - at(forecast(List.of(dose(4)), BOOST_OFF), 30);

        assertThat(withBoost).as("the boost can only lower the forecast").isLessThan(withoutBoost);
        // The walk covers the whole half hour, so the boost adds its margin over all of that insulin.
        assertThat(withoutBoost - withBoost)
                .as("20% more of the insulin that acted during the walk")
                .isEqualTo(insulinAlone * (EmpiricalTwinParams.LIVE_WALK_BOOST - 1), within(1e-9));
    }

    @Test
    @DisplayName("the boost fades over walkTail once the walk ends, then stops acting")
    void theBoostFadesAfterTheWalk() {
        List<EmpiricalEvent> walkAndDose = List.of(dose(4), walk(30));
        int tailEnd = 30 + (int) (BOOST_OFF.walkTail() * 60);

        double gapAtTailEnd = at(forecast(walkAndDose, BOOST_OFF), tailEnd)
                - at(forecast(walkAndDose, BOOST_ON), tailEnd);
        double gapAtHorizon = at(forecast(walkAndDose, BOOST_OFF), EmpiricalTwinEngine.HORIZON_MIN)
                - at(forecast(walkAndDose, BOOST_ON), EmpiricalTwinEngine.HORIZON_MIN);

        assertThat(gapAtTailEnd).as("the boost has taken something by the end of its fade").isPositive();
        assertThat(gapAtHorizon)
                .as("and nothing more after it, so the two paths stay a fixed distance apart")
                .isEqualTo(gapAtTailEnd, within(1e-9));
    }

    @Test
    @DisplayName("a multiplier below 1 is refused - walking does not weaken insulin")
    void aMultiplierBelowOneIsRefused() {
        assertThat(BOOST_ON.withWalkBoost(0.8)).isEqualTo(BOOST_ON);
        assertThat(BOOST_ON.withWalkBoost(Double.NaN)).isEqualTo(BOOST_ON);
        assertThat(BOOST_OFF.withWalkBoost(1).walkBoost()).isEqualTo(1);
    }
}
