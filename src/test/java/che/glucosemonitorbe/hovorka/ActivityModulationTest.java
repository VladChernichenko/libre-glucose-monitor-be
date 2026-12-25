package che.glucosemonitorbe.hovorka;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for the activity-modulation math (clamp, tail decay, gains). No ODE/Spring needed. */
class ActivityModulationTest {

    @Test
    @DisplayName("clampIntensity keeps a(t) within [0,1] and maps NaN to 0")
    void clampsIntensity() {
        assertThat(ActivityModulation.clampIntensity(Double.NaN)).isEqualTo(0.0);
        assertThat(ActivityModulation.clampIntensity(1.5)).isEqualTo(1.0);
        assertThat(ActivityModulation.clampIntensity(-0.5)).isEqualTo(0.0);
        assertThat(ActivityModulation.clampIntensity(0.4)).isEqualTo(0.4);
    }

    @Test
    @DisplayName("the sensitivity reservoir tracks activity, then decays with the configured half-life")
    void tailDecaysWithHalfLife() {
        ActivityModulation m = new ActivityModulation(1.0, 0.02, 120.0);
        assertThat(m.stepSensitivity(1.0)).isEqualTo(1.0);          // charges to current intensity

        double afterOneHalfLife = 0.0;
        for (int i = 0; i < 120; i++) afterOneHalfLife = m.stepSensitivity(0.0);
        assertThat(afterOneHalfLife).isCloseTo(0.5, org.assertj.core.data.Offset.offset(0.01));

        double afterTwoHalfLives = afterOneHalfLife;
        for (int i = 0; i < 120; i++) afterTwoHalfLives = m.stepSensitivity(0.0);
        assertThat(afterTwoHalfLives).isCloseTo(0.25, org.assertj.core.data.Offset.offset(0.01));
    }

    @Test
    @DisplayName("gains: sensitivity factor and insulin-independent uptake scale with intensity")
    void gainsScaleWithIntensity() {
        ActivityModulation m = new ActivityModulation();
        assertThat(m.insulinSensitivityFactor(0.0)).isEqualTo(1.0);
        assertThat(m.insulinSensitivityFactor(1.0)).isEqualTo(1.0 + ActivityModulation.GAIN_INSULIN);
        assertThat(m.uptakeRate(0.0)).isEqualTo(0.0);
        assertThat(m.uptakeRate(1.0)).isEqualTo(ActivityModulation.GAIN_INDEP);
    }

    @Test
    @DisplayName("the late phase adds its share of the gain, and a zero late intensity adds nothing")
    void latePhaseAddsItsShareOfTheGain() {
        ActivityModulation m = new ActivityModulation();

        assertThat(m.insulinSensitivityFactor(0.7, 0.0))
                .as("no late phase leaves the factor exactly as the one-argument form")
                .isEqualTo(m.insulinSensitivityFactor(0.7));
        assertThat(m.insulinSensitivityFactor(0.0, 1.0))
                .as("the delayed window alone, at full intensity")
                .isEqualTo(1.0 + ActivityModulation.GAIN_INSULIN * ActivityModulation.LATE_GAIN_SHARE);
        assertThat(m.insulinSensitivityFactor(0.0, 0.5))
                .as("half intensity, half the share")
                .isEqualTo(1.0 + ActivityModulation.GAIN_INSULIN * ActivityModulation.LATE_GAIN_SHARE * 0.5);
    }

    @Test
    @DisplayName("the delayed window opens 7 h after a session and closes at 11 h")
    void theDelayedWindowSitsWhereTheStudyFoundIt() {
        assertThat(ActivityModulation.LATE_START_MIN).isEqualTo(7 * 60.0);
        assertThat(ActivityModulation.LATE_END_MIN).isEqualTo(11 * 60.0);
        // A 120-min half-life leaves almost nothing of the acute tail by then, which is the point.
        ActivityModulation m = new ActivityModulation();
        m.stepSensitivity(1.0);
        double tail = 1.0;
        for (int i = 0; i < 7 * 60; i++) tail = m.stepSensitivity(0.0);
        assertThat(tail).as("the acute tail cannot reach the delayed window").isLessThan(0.1);
    }
}
