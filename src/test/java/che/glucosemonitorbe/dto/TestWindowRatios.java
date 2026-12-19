package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.domain.MealWindow;

/** Test helper: one insulin-to-carb ratio in all four meal windows, as a single ratio used to give. */
public final class TestWindowRatios {

    private TestWindowRatios() {
    }

    /** Sets {@code gramsPerUnit} (null = no ratio) as the ratio of every meal window by setting each window's CSF from the ISF already on {@code s}; returns {@code s}. */
    public static UserSettingsDTO setAll(UserSettingsDTO s, Double gramsPerUnit) {
        s.setCsfFromRatio(MealWindow.BREAKFAST, gramsPerUnit);
        s.setCsfFromRatio(MealWindow.LUNCH, gramsPerUnit);
        s.setCsfFromRatio(MealWindow.DINNER, gramsPerUnit);
        s.setCsfFromRatio(MealWindow.NIGHT, gramsPerUnit);
        return s;
    }
}
