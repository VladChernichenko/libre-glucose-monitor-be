package che.glucosemonitorbe.hovorka;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Pins the duplications surfaced by the 2026-08-08 dual-computation audit.
 *
 * <p>Every assertion here binds two declarations of one number that agree today with nothing
 * enforcing it. These are not bug reports - they all pass at {@code 8b5d8c3}. They exist so that
 * a future edit to one side fails the build instead of silently desynchronising the two, which
 * is the failure mode the audit was commissioned to find and which a markdown finding cannot
 * prevent.
 *
 * <p>Findings pinned: {@code 06-basal-egp.md}
 * (PEAK_X3_BASAL), {@code 07-gut-rates.md} (the 1.68 literal, weak form only - see that fragment
 * and {@code 10-pinning-tests.md} for why the strong form is unreachable here).
 *
 * <p>If one of these fails, do not widen the tolerance. Re-derive the constant, or unify the
 * declarations.
 */
class DuplicatedConstantPinningTest {

    // -- 06-basal-egp.md ------------------------------------------------------

    @Test
    @DisplayName("PEAK_X3_BASAL stays consistent with 1 - F01_PER_KG/EGP0_PER_KG")
    void peakX3Basal_matchesItsDerivation() {
        double derived = 1.0 - HovorkaParameters.F01_PER_KG / HovorkaParameters.EGP0_PER_KG;

        // The declared constant is that derivation rounded to 2 dp (0.39751... -> 0.40). The
        // tolerance pins the RELATIONSHIP, not the literal: move F01_PER_KG or EGP0_PER_KG and
        // this fails, which is the point. The nearest pre-existing test
        // (HovorkaOdeSolverTest.basalResolver_suppressionCurve_followsExpectedProfile) asserts
        // suppressionCurve() == PEAK_X3_BASAL, which is self-referential and would still pass if
        // the constant were changed to 0.50.
        assertThat(BasalInsulinResolver.PEAK_X3_BASAL)
                .as("PEAK_X3_BASAL (%s) is documented at BasalInsulinResolver:34-35 as "
                        + "1 - F01/EGP0 = %s; one of the three constants moved", 
                        BasalInsulinResolver.PEAK_X3_BASAL, derived)
                .isCloseTo(derived, within(0.005));
    }

    // -- 07-gut-rates.md --------------------------------------------------------

    @Test
    @DisplayName("HALF_LIFE_TO_TMAX_G is the single source for the 2-compartment factor")
    void halfLifeToTMaxG_pinnedAtItsPublishedValue() {
        // HovorkaOdeSolver.derivatives hardcodes `p.tMaxG() * 1.68` instead of reading this constant,
        // while three other sites in src/main read the constant. The strong pin - asserting derivatives()
        // and the warm-up replay produce the same four effective rates - is NOT reachable: the
        // replay's derivation is inline inside the private HovorkaGlucosePredictionService
        // .buildWarmState, and extracting it is a production change this audit forbids.
        // Until that literal is unified, this makes a change to the named constant fail loudly
        // rather than silently desynchronise the ODE from every caller that respects it.
        assertThat(HovorkaParameterService.HALF_LIFE_TO_TMAX_G)
                .as("HovorkaOdeSolver.derivatives hardcodes 1.68; changing this constant alone would "
                        + "desynchronise the ODE from the warm-up replay and from the user and "
                        + "rescue tMaxG built in HovorkaParameterService")
                .isEqualTo(1.68);
    }
}
