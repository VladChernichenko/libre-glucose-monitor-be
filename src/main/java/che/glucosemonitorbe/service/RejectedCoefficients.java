package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.CoefficientSet;
import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.domain.MealWindow;

import java.util.List;

/** Whether a proposal repeats values the user recently restored away from. */
final class RejectedCoefficients {

    /** A ratio proposal closer than this fraction to a rejected ratio is the same proposal. */
    private static final double REJECTED_RATIO_TOLERANCE = 0.10;
    /** Ratios of the previous and the accepted set this close [g/U] mean the change left the ratio alone. */
    private static final double SAME_RATIO_TOLERANCE = 0.05;

    private RejectedCoefficients() {}

    /** Rejected only if the restored change had moved the window's ISF, and the proposal is closer than the margin. */
    static boolean isRejectedIsf(List<CoefficientVerification> restored, MealWindow w, double proposed,
                                         double currentIsf) {
        for (CoefficientVerification v : restored) {
            double before = effectiveIsf(v.getPrevious(), w, currentIsf);
            double rejected = effectiveIsf(v.getApplied(), w, currentIsf);
            if (!CoefficientSet.same(before, rejected)
                    && Math.abs(proposed - rejected) < IsfMealWindowSuggestionService.MIN_DELTA_ISF - 1e-9) return true;
        }
        return false;
    }

    /** As {@link #isRejectedIsf}, on the ratio: a coefficient re-priced at the same ratio rejects nothing. */
    static boolean isRejectedRatio(List<CoefficientVerification> restored, MealWindow w, double proposed,
                                           double currentIsf) {
        for (CoefficientVerification v : restored) {
            Double before = effectiveRatio(v.getPrevious(), w, currentIsf);
            Double rejected = effectiveRatio(v.getApplied(), w, currentIsf);
            if (rejected == null || (before != null && Math.abs(rejected - before) <= SAME_RATIO_TOLERANCE)) {
                continue;
            }
            if (Math.abs(proposed - rejected) < REJECTED_RATIO_TOLERANCE * rejected - 1e-9) return true;
        }
        return false;
    }

    /** A record made before every window had a value: the window's current ISF stands in. */
    private static double effectiveIsf(CoefficientSet s, MealWindow w, double currentIsf) {
        Double isf = isf(s, w);
        return isf != null && isf > 0 ? isf : currentIsf;
    }

    /** g/U; null without a coefficient. */
    private static Double effectiveRatio(CoefficientSet s, MealWindow w, double currentIsf) {
        Double csf = csf(s, w);
        return csf == null || csf <= 0 ? null : 10.0 * effectiveIsf(s, w, currentIsf) / csf;
    }

    private static Double isf(CoefficientSet s, MealWindow w) {
        return switch (w) {
            case BREAKFAST -> s.isfBreakfast();
            case LUNCH -> s.isfLunch();
            case DINNER -> s.isfDinner();
            case NIGHT -> s.isfNight();
        };
    }

    private static Double csf(CoefficientSet s, MealWindow w) {
        return switch (w) {
            case BREAKFAST -> s.csfBreakfast();
            case LUNCH -> s.csfLunch();
            case DINNER -> s.csfDinner();
            case NIGHT -> s.csfNight();
        };
    }
}
