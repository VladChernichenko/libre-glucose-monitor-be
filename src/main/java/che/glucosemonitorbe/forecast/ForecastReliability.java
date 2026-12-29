package che.glucosemonitorbe.forecast;

import java.util.ArrayList;
import java.util.List;

/**
 * Whether a forecast is reliable enough to show. Each check gives a factor from 0 (the forecast is
 * guessing) to 1 (no doubt from this check); the score is the lowest factor, and the forecast is
 * shown when the score reaches {@link Thresholds#minScore()}. The reasons list every check whose
 * factor is below 1, worst first, so the app can say why a forecast is missing.
 *
 * <p>The checks look for glucose moving in a way the logged inputs cannot explain. The models step
 * forward from logged carbs, insulin and activity; when nothing is logged, a fast move is either
 * something unlogged (food, rescue carbs, stress) or a rebound, and the forecast can only carry the
 * current slope forward. That is the case where a correction priced off the forecast is most
 * dangerous.</p>
 *
 * <ul>
 *   <li>{@link Reason#UNEXPLAINED_CHANGE}: nothing logged or acting, yet the CGM moves fast.</li>
 *   <li>{@link Reason#REBOUND_AFTER_LOW}: rising out of a recent low with no carbs logged since.</li>
 *   <li>{@link Reason#MODELS_DISAGREE}: the two engines' 2 h forecasts are far apart (BOTH only).</li>
 *   <li>{@link Reason#LEARNING}: the forecast has not yet got enough of this user's meals right
 *       (a new user, or one with little data).</li>
 * </ul>
 *
 * <p>Pure: no clock, no I/O. A check that lacks its input (an unknown trend, no recent low, no
 * second engine) gives 1, so missing data never hides a forecast on its own.</p>
 *
 * @param goodMeals       meals the forecast got right among the last 15 scored, so the app can show the learning progress;
 *                        null when unknown or there is no learning gate
 * @param goodMealsNeeded how many the learning gate asks for; null together with {@code goodMeals}
 */
public record ForecastReliability(boolean shown, double score, List<Reason> reasons,
                                  Integer goodMeals, Integer goodMealsNeeded) {

    public ForecastReliability(boolean shown, double score, List<Reason> reasons) {
        this(shown, score, reasons, null, null);
    }

    public enum Reason { UNEXPLAINED_CHANGE, REBOUND_AFTER_LOW, MODELS_DISAGREE, LEARNING }

    /**
     * What the checks read, all glucose in mmol/L.
     *
     * @param trendMmolPerMin  the CGM trend the forecast started from; null when unknown
     * @param currentMmol      the glucose the forecast started from
     * @param recentLowMmol    the lowest stored reading in the rebound lookback; null when none
     * @param inputsLogged     carbs, rapid insulin or activity logged within the input lookback
     * @param carbsSinceLow    carbs (a meal or rescue carbs) logged since the start of the rebound lookback
     * @param cobGrams         carbs on board now
     * @param iobUnits         rapid insulin on board now
     * @param twoHourMmol      the shown engine's 2 h forecast; null when none
     * @param otherTwoHourMmol the second engine's 2 h forecast (prediction engine BOTH); null otherwise
     * @param goodMeals        this user's meals the forecast got right, at both 1 h and 2 h; null when
     *                         unknown
     */
    public record Inputs(Double trendMmolPerMin, double currentMmol, Double recentLowMmol,
                         boolean inputsLogged, boolean carbsSinceLow, double cobGrams, double iobUnits,
                         Double twoHourMmol, Double otherTwoHourMmol, Integer goodMeals) {
        public Inputs(Double trendMmolPerMin, double currentMmol, Double recentLowMmol,
                      boolean inputsLogged, boolean carbsSinceLow, double cobGrams, double iobUnits,
                      Double twoHourMmol, Double otherTwoHourMmol) {
            this(trendMmolPerMin, currentMmol, recentLowMmol, inputsLogged, carbsSinceLow, cobGrams, iobUnits,
                    twoHourMmol, otherTwoHourMmol, null);
        }
    }

    /**
     * The tunables (app.forecast-reliability). Each check ramps linearly from 1 at its start value to
     * 0 at its full value.
     */
    public record Thresholds(double minScore,
                             double calmTrendMmolPerMin, double unexplainedTrendMmolPerMin,
                             double idleCobGrams, double idleIobUnits,
                             double lowMmol, double reboundRiseStartMmol, double reboundRiseFullMmol,
                             double disagreeStartMmol, double disagreeFullMmol, int minGoodMealsToForecast) {

        /** As the canonical constructor, with no learning gate (0 checks needed). */
        public Thresholds(double minScore, double calmTrendMmolPerMin, double unexplainedTrendMmolPerMin,
                          double idleCobGrams, double idleIobUnits, double lowMmol, double reboundRiseStartMmol,
                          double reboundRiseFullMmol, double disagreeStartMmol, double disagreeFullMmol) {
            this(minScore, calmTrendMmolPerMin, unexplainedTrendMmolPerMin, idleCobGrams, idleIobUnits, lowMmol,
                    reboundRiseStartMmol, reboundRiseFullMmol, disagreeStartMmol, disagreeFullMmol, 0);
        }

        /**
         * Defaults. The phone sends its trend from the arrow (0.033 / 0.067 / 0.100 mmol/L per min for
         * one, two or three steps up), so 0.04 to 0.09 leaves a 45-degree arrow alone, flags a
         * single arrow (0.46) and gives a double arrow 0. No forecast until 10 of the
         * user's meals were forecast right.
         */
        public static Thresholds defaults() {
            return new Thresholds(0.5, 0.04, 0.09, 5.0, 0.3, 4.5, 1.0, 3.0, 2.0, 4.0, 10);
        }
    }

    /** Factors this close to 1 are not reported as a reason. */
    private static final double EPS = 1e-9;

    public static ForecastReliability assess(Inputs in, Thresholds t) {
        double unexplained = unexplainedChange(in, t);
        double rebound = reboundAfterLow(in, t);
        double disagree = modelsDisagree(in, t);
        double learning = learning(in, t);
        double score = Math.min(Math.min(unexplained, rebound), Math.min(disagree, learning));

        List<Factor> below = new ArrayList<>();
        if (unexplained < 1 - EPS) below.add(new Factor(Reason.UNEXPLAINED_CHANGE, unexplained));
        if (rebound < 1 - EPS) below.add(new Factor(Reason.REBOUND_AFTER_LOW, rebound));
        if (disagree < 1 - EPS) below.add(new Factor(Reason.MODELS_DISAGREE, disagree));
        if (learning < 1 - EPS) below.add(new Factor(Reason.LEARNING, learning));
        below.sort((a, b) -> Double.compare(a.value(), b.value()));
        List<Reason> reasons = below.stream().map(Factor::reason).toList();

        double rounded = Math.round(score * 100.0) / 100.0;
        boolean counted = in.goodMeals() != null && t.minGoodMealsToForecast() > 0;
        return new ForecastReliability(score >= t.minScore() - EPS, rounded, reasons,
                counted ? in.goodMeals() : null, counted ? t.minGoodMealsToForecast() : null);
    }

    private record Factor(Reason reason, double value) {}

    /** Nothing logged or acting, so any fast move is something the model cannot see. */
    static double unexplainedChange(Inputs in, Thresholds t) {
        Double trend = in.trendMmolPerMin();
        if (trend == null || !Double.isFinite(trend)) return 1;
        boolean idle = !in.inputsLogged() && in.cobGrams() < t.idleCobGrams() && in.iobUnits() < t.idleIobUnits();
        if (!idle) return 1;
        return 1 - ramp(Math.abs(trend), t.calmTrendMmolPerMin(), t.unexplainedTrendMmolPerMin());
    }

    /** Rising out of a recent low with no carbs logged since: the rescue (or a rebound) is unlogged. */
    static double reboundAfterLow(Inputs in, Thresholds t) {
        Double low = in.recentLowMmol();
        if (low == null || !Double.isFinite(low) || low >= t.lowMmol() || in.carbsSinceLow()) return 1;
        return 1 - ramp(in.currentMmol() - low, t.reboundRiseStartMmol(), t.reboundRiseFullMmol());
    }

    /** The two engines' 2 h forecasts are far apart: at least one of them is wrong. */
    static double modelsDisagree(Inputs in, Thresholds t) {
        Double a = in.twoHourMmol();
        Double b = in.otherTwoHourMmol();
        if (a == null || b == null || !Double.isFinite(a) || !Double.isFinite(b)) return 1;
        return 1 - ramp(Math.abs(a - b), t.disagreeStartMmol(), t.disagreeFullMmol());
    }

    /**
     * The app has not yet forecast enough of this user's meals right: 0 until
     * {@code minGoodMealsToForecast} of them, then 1. A step, not a ramp: a forecast shown at
     * "half confidence" to someone the app has never checked would still be a guess.
     */
    static double learning(Inputs in, Thresholds t) {
        Integer meals = in.goodMeals();
        if (meals == null || t.minGoodMealsToForecast() <= 0) return 1;
        return meals >= t.minGoodMealsToForecast() ? 1 : 0;
    }

    /** 0 at or below {@code start}, 1 at or above {@code full}, linear between. */
    static double ramp(double x, double start, double full) {
        if (full <= start) return x >= full ? 1 : 0;
        if (x <= start) return 0;
        if (x >= full) return 1;
        return (x - start) / (full - start);
    }
}
