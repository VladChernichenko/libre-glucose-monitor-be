package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.dto.PredictionPointDTO;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.DoubleUnaryOperator;

/**
 * Scores a forecast curve by how far and how long it leaves the tight range
 * [{@link #HYPO}, {@link #TIGHT_HIGH}] mmol/L during the {@link #WINDOW_MIN} minutes after a meal.
 * Lower is better. The score is a total (not a mean) so windows of equal length compare.
 *
 * <p>Per-minute cost: 0 inside the tight range; {@code g - 7.8} above it, plus
 * {@link #ABOVE_10_EXTRA} above {@link #RANGE_HIGH}; {@code HYPO_BASE + HYPO_WEIGHT * (3.9 - g)^2}
 * below it. {@code HYPO_BASE} exceeds the worst high cost at the 25 mmol/L clamp, so any hypo
 * minute outranks any high minute.
 */
public final class TightRangeWaitScore {

    public static final double TIGHT_HIGH = 7.8;
    public static final double RANGE_HIGH = 10.0;
    public static final double HYPO = 3.9;
    public static final double ABOVE_10_EXTRA = 2.0;
    public static final double HYPO_BASE = 20.0;
    public static final double HYPO_WEIGHT = 50.0;
    public static final int WINDOW_MIN = 240;

    private TightRangeWaitScore() {
    }

    /** Total cost over the window (lower is better). */
    public static double score(List<PredictionPointDTO> curve, LocalDateTime mealAt) {
        return integrate(curve, mealAt, TightRangeWaitScore::cost);
    }

    /** Minutes of the window spent inside the tight range (both edges inclusive). */
    public static double minutesInTightRange(List<PredictionPointDTO> curve, LocalDateTime mealAt) {
        return integrate(curve, mealAt, g -> g >= HYPO && g <= TIGHT_HIGH ? 1.0 : 0.0);
    }

    private static double cost(double g) {
        if (g < HYPO) {
            double d = HYPO - g;
            return HYPO_BASE + HYPO_WEIGHT * d * d;
        }
        if (g <= TIGHT_HIGH) {
            return 0.0;
        }
        double c = g - TIGHT_HIGH;
        return g > RANGE_HIGH ? c + ABOVE_10_EXTRA : c;
    }

    /** Trapezoid over consecutive usable points inside [mealAt, mealAt + WINDOW_MIN]. */
    private static double integrate(List<PredictionPointDTO> curve, LocalDateTime mealAt, DoubleUnaryOperator f) {
        if (curve == null || mealAt == null) {
            return 0.0;
        }
        LocalDateTime end = mealAt.plusMinutes(WINDOW_MIN);
        double total = 0.0;
        LocalDateTime prevT = null;
        double prevV = 0.0;
        for (PredictionPointDTO p : curve) {
            if (p == null || p.getTimestamp() == null || p.getPredictedGlucose() == null) {
                continue;
            }
            LocalDateTime t = p.getTimestamp();
            if (t.isBefore(mealAt) || t.isAfter(end)) {
                continue;
            }
            double v = f.applyAsDouble(p.getPredictedGlucose());
            if (prevT != null) {
                double minutes = Duration.between(prevT, t).toSeconds() / 60.0;
                total += minutes * (prevV + v) / 2.0;
            }
            prevT = t;
            prevV = v;
        }
        return total;
    }
}
