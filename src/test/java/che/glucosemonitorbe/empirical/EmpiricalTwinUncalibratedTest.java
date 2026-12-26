package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.domain.MealWindow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which dosing settings a forecast had to stand in a default for.
 *
 * <p>{@link EmpiricalTwinParams#forUser} falls back to the model's defaults for a missing or
 * implausible ISF or carb ratio, and those defaults are one person's: 27 mg/dL per U, and 7 and
 * 10 g per U. A forecast drawn with them for anyone else is wrong by the ratio of the two
 * sensitivities, and nothing in the response used to say that a substitution had happened. These
 * tests hold the reporting to the same rule the fallback itself uses, so the two cannot drift.</p>
 */
class EmpiricalTwinUncalibratedTest {

    private static final double DIA_H = 4;
    private static final double PEAK_MIN = 55;

    private static Map<MealWindow, Double> everyWindow(double gramsPerUnit) {
        return Map.of(MealWindow.BREAKFAST, gramsPerUnit, MealWindow.LUNCH, gramsPerUnit,
                MealWindow.DINNER, gramsPerUnit, MealWindow.NIGHT, gramsPerUnit);
    }

    @Test
    @DisplayName("a user with both settings has nothing substituted")
    void bothSettingsPresent_reportsNothing() {
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, 9.0, Map.of()))
                .as("the ratio in force covers every window").isEmpty();
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, null, everyWindow(9.0)))
                .as("a ratio for each window needs no ratio in force").isEmpty();
    }

    @Test
    @DisplayName("a missing ISF or carb ratio is named")
    void missingSettingsAreNamed() {
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(null, 9.0, Map.of()))
                .containsExactly("insulin sensitivity");
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, null, Map.of()))
                .containsExactly("carb ratio");
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(null, null, null))
                .containsExactly("insulin sensitivity", "carb ratio");
    }

    @Test
    @DisplayName("a saved 2.0 g per U falls back as silently as a blank one, and is named too")
    void anImplausibleCarbRatioIsNamed() {
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, 2.0, Map.of()))
                .as("below the plausible floor, so forUser substitutes its own")
                .containsExactly("carb ratio");
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, 40.0, Map.of()))
                .as("above the ceiling").containsExactly("carb ratio");
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, EmpiricalTwinParams.MIN_PLAUSIBLE_CR,
                Map.of())).as("the floor itself is a real setting").isEmpty();
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, EmpiricalTwinParams.MAX_PLAUSIBLE_CR,
                Map.of())).as("so is the ceiling").isEmpty();
    }

    @Test
    @DisplayName("one window without a ratio is reported when there is no ratio in force either")
    void oneWindowWithoutARatioIsReported() {
        Map<MealWindow, Double> breakfastOnly = Map.of(MealWindow.BREAKFAST, 7.0);

        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, null, breakfastOnly))
                .as("lunch, dinner and night have nothing to fall back on but the default")
                .containsExactly("carb ratio");
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, 9.0, breakfastOnly))
                .as("the ratio in force covers the other three")
                .isEmpty();
    }

    @Test
    @DisplayName("what is reported is exactly what forUser substitutes")
    void theReportMatchesWhatIsActuallySubstituted() {
        EmpiricalTwinParams defaults = EmpiricalTwinParams.defaults();

        EmpiricalTwinParams substituted = EmpiricalTwinParams.forUser(null, 2.0, Map.of(), DIA_H, PEAK_MIN);
        assertThat(substituted.isf()).as("one person's ISF stood in").isEqualTo(defaults.isf());
        assertThat(substituted.crLunch()).as("and one person's carb ratio").isEqualTo(defaults.crLunch());
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(null, 2.0, Map.of()))
                .as("both of which are reported")
                .containsExactly("insulin sensitivity", "carb ratio");

        EmpiricalTwinParams ownNumbers = EmpiricalTwinParams.forUser(1.5, 9.0, Map.of(), DIA_H, PEAK_MIN);
        assertThat(ownNumbers.isf()).as("the user's own ISF, in mg/dL per U")
                .isEqualTo(1.5 * EmpiricalTwinEngine.MGDL_PER_MMOL);
        assertThat(ownNumbers.crLunch()).isEqualTo(9.0);
        assertThat(EmpiricalTwinParams.uncalibratedDosingInputs(1.5, 9.0, Map.of()))
                .as("so nothing is reported").isEmpty();
    }
}
