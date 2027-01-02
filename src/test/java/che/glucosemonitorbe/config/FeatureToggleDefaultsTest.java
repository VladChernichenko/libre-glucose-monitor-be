package che.glucosemonitorbe.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shipped defaults of the forecast terms that a backtest turned off.
 *
 * <p>Replaying this user's own 86 golden anchors through the engine showed each of these three
 * costing accuracy against the CGM readings beside them: carrying the measured trend added 12.0
 * mg/dL to the error at +1 h, the delayed exercise phase 6.1 mg/dL on the anchors it moved, and the
 * walking insulin boost 7.9 mg/dL on its own. So they went in switched off, with the mechanism in
 * place and the coefficients documented, until a replay on denser CGM says otherwise.</p>
 *
 * <p>Nothing held that in place. When they were switched off, two cases in
 * {@code EmpiricalEnginePredictionE2ETest} silently began to fail, because they had been written
 * while the terms were on and never said so. This test is the guard that was missing: a change to
 * any of these defaults fails here, where the reason is written down, rather than somewhere that
 * only looks broken.</p>
 */
class FeatureToggleDefaultsTest {

    private final FeatureToggleConfig config = new FeatureToggleConfig();

    @Test
    @DisplayName("the three terms the backtest cost accuracy on are off until someone refits them")
    void theBacktestedTermsShipOff() {
        assertThat(config.isEmpiricalTrendCarryEnabled())
                .as("carrying the CGM trend: +12.0 mg/dL of error at +1 h on the golden anchors")
                .isFalse();
        assertThat(config.isExerciseLatePhaseEnabled())
                .as("the delayed exercise phase: +6.1 mg/dL on the 22 anchors it moved")
                .isFalse();
        assertThat(config.isWalkInsulinBoostEnabled())
                .as("the walking insulin boost: +7.9 mg/dL on the 34 anchors it moved")
                .isFalse();
    }

    @Test
    @DisplayName("the terms that held their ground, or change nothing yet, are on")
    void theRestShipOn() {
        assertThat(config.isAlcoholMorningWindowEnabled())
                .as("the only live term the backtest did not punish")
                .isTrue();
        assertThat(config.isAlcoholFromNotesEnabled()).isTrue();
        assertThat(config.isAlcoholHalvedEnabled())
                .as("the per-drink fall is halved at the user's own request")
                .isTrue();
        assertThat(config.isFatMagnitudeEnabled())
                .as("untestable on the golden anchors, which record fat as a flag and not a weight")
                .isTrue();
    }
}
