package che.glucosemonitorbe.hovorka;

import che.glucosemonitorbe.domain.CarbsEntry;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Delayed glucose from protein (gluconeogenesis), modelled as a slow-carb equivalent entry at
 * {@code meal + ONSET_MIN}. A big protein portion raises glucose 1.5-3 h after the meal, after a
 * normal rapid bolus has mostly worn off - the late half of the "early low, late high" pattern.
 *
 * <p>Used by the dashboard forecast (logged and what-if meals) and by the calibration replay,
 * which rebuilds that forecast at past anchors so the twin can be fitted against CGM; the same
 * steak adds the same late rise in both.
 * Fat is deliberately not converted: its effect is gastric delay, modelled by the GLP-1 ileal
 * brake in the Hovorka solver; adding fat kcal here caused a +1.1 mmol/L meal-tail overshoot in
 * the backtest.</p>
 */
public final class ProteinGluconeogenesis {

    /** Onset of the protein rise after the meal [min] (GNG peaks around 3-4 h). */
    public static final int    ONSET_MIN            = 120;
    /** Share of protein that is glucogenic. */
    public static final double GLUCOGENIC_FRACTION  = 0.50;
    /**
     * Grams of slow-carb-equivalent glucose per gram of protein (Warsaw Protocol adapted):
     * 4 kcal/g ÷ 100 kcal/FPU × 10 g carb/FPU = 0.40 g/g.
     */
    public static final double CARB_FACTOR          = 0.40;
    /** Minimum equivalent carbs [g] worth an entry (≈ 0.2 FPU). */
    public static final double MIN_EQUIV_G          = 2.0;
    /** {@code mealType} of the equivalent entry. */
    public static final String MEAL_TYPE            = "fpu-equiv";

    private ProteinGluconeogenesis() {}

    /** Slow-carb equivalent grams for {@code proteinG} at the given glucogenic fraction. */
    public static double equivalentCarbs(double proteinG, double glucogenicFraction) {
        return Math.max(0.0, proteinG) * glucogenicFraction * CARB_FACTOR;
    }

    /**
     * {@code entries} plus one delayed-glucose entry per meal whose protein clears
     * {@link #MIN_EQUIV_G}. The input list is not modified; the added entries carry no protein,
     * so applying this twice does not expand them again.
     */
    public static List<CarbsEntry> withDelayedProteinGlucose(List<CarbsEntry> entries) {
        List<CarbsEntry> out = new ArrayList<>(entries);
        for (CarbsEntry meal : entries) {
            if (meal.getTimestamp() == null || meal.getProtein() == null) continue;
            if (MEAL_TYPE.equals(meal.getMealType())) continue;
            double equiv = equivalentCarbs(meal.getProtein(), GLUCOGENIC_FRACTION);
            if (equiv < MIN_EQUIV_G) continue;
            CarbsEntry delayed = CarbsEntry.builder()
                    .id(UUID.randomUUID())
                    .timestamp(meal.getTimestamp().plusMinutes(ONSET_MIN))
                    .carbs(equiv)
                    .mealType(MEAL_TYPE)
                    .userId(meal.getUserId())
                    .build();
            // Inherit the meal's absorption kinetics: the delayed glucose comes from the same meal,
            // so it absorbs at that meal's GI and fiber, not at the default GI 70. (With the old
            // shared gut a bare entry also switched the meal's remaining carbs to fast absorption
            // - +3 mmol/L at 4 h from 12 g; per-meal chains no longer couple them.)
            delayed.setEstimatedGi(meal.getEstimatedGi());
            delayed.setFiber(meal.getFiber());
            delayed.setAbsorptionSpeedClass(meal.getAbsorptionSpeedClass());
            out.add(delayed);
        }
        return out;
    }

    /** A protein rise that starts within the forecast, or started less than this long ago [min]. */
    public static final int LATE_RISE_ACTIVE_MIN = 120;

    /**
     * Smallest protein rise [g slow-carb equivalent] worth a banner (≈ 50 g protein, about a
     * 1.5-2 mmol/L late rise). Smaller rises stay in the forecast; they are just not called out.
     */
    public static final double LATE_RISE_BANNER_MIN_G = 10.0;

    /** The delayed protein glucose the forecast is about to show (or is showing). */
    public record LateRise(LocalDateTime onsetAt, double carbEquivalentG) {}

    /**
     * The earliest delayed-protein entry in {@code modelEntries} (output of
     * {@link #withDelayedProteinGlucose}) whose onset is in {@code (now - 2 h, now + horizon]},
     * with the grams of all such entries summed; empty when there is none or when the sum is below
     * {@link #LATE_RISE_BANNER_MIN_G}.
     */
    public static Optional<LateRise> lateRise(List<CarbsEntry> modelEntries, LocalDateTime now, int horizonMin) {
        List<CarbsEntry> active = modelEntries.stream()
                .filter(e -> MEAL_TYPE.equals(e.getMealType()) && e.getTimestamp() != null)
                .filter(e -> e.getTimestamp().isAfter(now.minusMinutes(LATE_RISE_ACTIVE_MIN))
                        && !e.getTimestamp().isAfter(now.plusMinutes(horizonMin)))
                .sorted(Comparator.comparing(CarbsEntry::getTimestamp))
                .toList();
        if (active.isEmpty()) return Optional.empty();
        double g = active.stream().mapToDouble(e -> e.getCarbs() == null ? 0 : e.getCarbs()).sum();
        if (g < LATE_RISE_BANNER_MIN_G) return Optional.empty();
        return Optional.of(new LateRise(active.get(0).getTimestamp(), Math.round(g * 10.0) / 10.0));
    }
}
