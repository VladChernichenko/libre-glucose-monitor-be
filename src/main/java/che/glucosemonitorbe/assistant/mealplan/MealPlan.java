package che.glucosemonitorbe.assistant.mealplan;

import java.util.List;

/**
 * A meal card: nutrition ranges always; dose and pause only with a fresh CGM reading and an
 * accepted calculation.
 *
 * @param refusalCode {@code DosingRefusalReason} name when the calculator refused, else null
 * @param stale       true when no fresh CGM reading exists (then dose, refusalCode and pause are null)
 * @param history     the history-dose banner (spec 6.6) when it should show, else null
 * @param giBorrowedFoods foods whose GI is borrowed from a similar food, as "item \u2190 donor"; never null
 */
public record MealPlan(NutritionRange carbs, NutritionRange fat, NutritionRange protein, NutritionRange fiber,
                       Double gi, String patternLabel, Double doseUnits, String refusalCode, PauseChoice pause,
                       boolean stale, HistoryDose history, List<String> giBorrowedFoods) {

    public MealPlan {
        giBorrowedFoods = giBorrowedFoods == null ? List.of() : List.copyOf(giBorrowedFoods);
    }

    /** The meal alone, for the diary build: no dose, pause or past-meal dosing. */
    public MealPlan diaryOnly() {
        return new MealPlan(carbs, fat, protein, fiber, gi, patternLabel, null, "DIARY_ONLY", null, stale, null,
                giBorrowedFoods);
    }

    /** A plan with no borrowed GI. */
    public MealPlan(NutritionRange carbs, NutritionRange fat, NutritionRange protein, NutritionRange fiber,
                    Double gi, String patternLabel, Double doseUnits, String refusalCode, PauseChoice pause,
                    boolean stale, HistoryDose history) {
        this(carbs, fat, protein, fiber, gi, patternLabel, doseUnits, refusalCode, pause, stale, history, List.of());
    }

    /** A plan without a history banner. */
    public MealPlan(NutritionRange carbs, NutritionRange fat, NutritionRange protein, NutritionRange fiber,
                    Double gi, String patternLabel, Double doseUnits, String refusalCode, PauseChoice pause,
                    boolean stale) {
        this(carbs, fat, protein, fiber, gi, patternLabel, doseUnits, refusalCode, pause, stale, null);
    }

    /** The same plan marked with the meal's borrowed-GI foods. */
    public MealPlan withGiBorrowedFoods(List<String> foods) {
        return new MealPlan(carbs, fat, protein, fiber, gi, patternLabel, doseUnits, refusalCode, pause, stale,
                history, foods);
    }
}
