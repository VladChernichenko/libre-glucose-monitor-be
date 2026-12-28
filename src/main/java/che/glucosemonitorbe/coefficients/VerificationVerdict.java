package che.glucosemonitorbe.coefficients;

import java.util.List;

/** Judges forecasts made with the new coefficients against the same ones made with the old. */
public final class VerificationVerdict {

    /** Forecasts closer than this (mmol/L) at every checkable horizon say nothing about the change. */
    static final double MIN_FORECAST_DIFFERENCE = 0.2;
    static final int MIN_PAIRS = 8;
    /** Difference of mean errors (mmol/L) that counts as better or worse. */
    static final double ERROR_MARGIN = 0.5;
    /** The winning side must be strictly closer in at least 2/3 of pairs. */
    static final int WIN_NUMERATOR = 2;
    static final int WIN_DENOMINATOR = 3;
    /** Absorbs floating-point error at the thresholds. */
    private static final double EPSILON = 1e-9;

    /** Old and new forecasts at +60 and +120 minutes with what glucose really was; any may be null. */
    public record Pair(Double old60, Double new60, Double actual60,
                       Double old120, Double new120, Double actual120) {}

    /** Mean errors are 0 when no pair could be used. */
    public record Result(Verdict verdict, int pairs, double errorOld, double errorNew) {}

    private VerificationVerdict() {}

    public static Result of(List<Pair> pairs) {
        int used = 0;
        int oldCloser = 0;
        int newCloser = 0;
        double oldSum = 0;
        double newSum = 0;
        for (Pair p : pairs == null ? List.<Pair>of() : pairs) {
            if (p == null) {
                continue;
            }
            // Only horizons with both forecasts and the fact count, for the difference rule and both errors.
            boolean has60 = p.old60() != null && p.new60() != null && p.actual60() != null;
            boolean has120 = p.old120() != null && p.new120() != null && p.actual120() != null;
            // A change that cannot be checked against a fact must not count as a tied pair.
            if (!(has60 && differs(p.old60(), p.new60()) || has120 && differs(p.old120(), p.new120()))) {
                continue;
            }
            int horizons = (has60 ? 1 : 0) + (has120 ? 1 : 0);
            double oldError = ((has60 ? Math.abs(p.old60() - p.actual60()) : 0)
                    + (has120 ? Math.abs(p.old120() - p.actual120()) : 0)) / horizons;
            double newError = ((has60 ? Math.abs(p.new60() - p.actual60()) : 0)
                    + (has120 ? Math.abs(p.new120() - p.actual120()) : 0)) / horizons;
            used++;
            oldSum += oldError;
            newSum += newError;
            if (oldError < newError - EPSILON) {
                oldCloser++;
            } else if (newError < oldError - EPSILON) {
                newCloser++;
            }
        }
        double errorOld = used == 0 ? 0 : oldSum / used;
        double errorNew = used == 0 ? 0 : newSum / used;
        return new Result(verdict(used, errorNew - errorOld, oldCloser, newCloser), used, errorOld, errorNew);
    }

    private static boolean differs(Double a, Double b) {
        return Math.abs(a - b) >= MIN_FORECAST_DIFFERENCE - EPSILON;
    }

    private static Verdict verdict(int used, double errorGrowth, int oldCloser, int newCloser) {
        if (used < MIN_PAIRS) {
            return Verdict.NOT_ENOUGH_DATA;
        }
        if (errorGrowth >= ERROR_MARGIN - EPSILON && isMajority(oldCloser, used)) {
            return Verdict.WORSE;
        }
        if (-errorGrowth >= ERROR_MARGIN - EPSILON && isMajority(newCloser, used)) {
            return Verdict.BETTER;
        }
        return Verdict.SAME;
    }

    private static boolean isMajority(int wins, int used) {
        return wins * WIN_DENOMINATOR >= used * WIN_NUMERATOR;
    }
}
