package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.hovorka.learning.PredictionReplayEngine.Reading;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;

/**
 * The empirical twin: a small, explainable forecasting model that steps a single glucose value
 * every 5 min for 240 min from the CGM value at the anchor, adding the increment of every logged
 * effect over each step.
 *
 * <p>A port of {@code specs/twin-port/twin-reference.js} (model v2.4), which stays the oracle:
 * {@code EmpiricalTwinGoldenTest} holds this class to it within 0.5 mg/dL. Pure - no Spring, no DB.
 * Glucose crosses the boundary in mmol/L like the rest of the backend; internally the model works
 * in mg/dL with its published constants.</p>
 *
 * <h3>Known limits (by design of the model, not of the port)</h3>
 * <ul>
 *   <li>Basal is assumed to hold glucose flat. The dawn window carries {@code driftDawn} once that
 *       has been fitted for the user; afternoon creep is still unmodelled.</li>
 *   <li>Heat exposure is logged but not modelled.</li>
 * </ul>
 */
public final class EmpiricalTwinEngine {

    /** mg/dL per mmol/L used by this model at its mmol/L boundary. */
    public static final double MGDL_PER_MMOL = GlucoseConversion.MGDL_PER_MMOL;

    /** Forecast step [min]. */
    public static final int STEP_MIN = 5;
    /** Forecast horizon [min]. */
    public static final int HORIZON_MIN = 240;

    /** Events count if logged at or before anchor + this: a dose and the meal it covers are one decision. */
    private static final double KNOWN_AHEAD_MIN = 20;
    /** CGM gaps longer than this have no interpolated value [min]. */
    private static final double MAX_GAP_MIN = 50;
    /** An anchor past the last reading may start from it if no older than this [min]. */
    private static final double MAX_STALE_MIN = 45;
    /** Reference glycemic index: food. */
    private static final double GI_REF_MEAL = 55;
    /** Reference glycemic index: drinks. */
    private static final double GI_REF_FAST = 65;
    /**
     * Carb quantities [g] bounding the two ramps of the size non-linearity. A randomised crossover
     * trial fed 31 people standardised breakfasts of 20, 50, 100 and 150 g, each dosed at the
     * eater's own insulin-to-carb ratio, and concluded that the 20 g and 150 g meals needed
     * stronger ratios than the ones in between; hypoglycaemia was in fact commonest at 50 g (42% of
     * participants) and 100 g (50%) and rarest at 20 g (20%) and 150 g (26%) (Cordon et al.,
     * <i>Diabet Med</i> 2022, doi:10.1111/dme.14675). The ramps run between the measured points, so
     * the correction is full at 20 g and at 150 g and nothing is extrapolated past either.
     */
    public static final double CARB_SMALL_G = 20;
    /** @see #CARB_SMALL_G */
    public static final double CARB_SMALL_REF_G = 50;
    /** @see #CARB_SMALL_G */
    public static final double CARB_LARGE_REF_G = 100;
    /** @see #CARB_SMALL_G */
    public static final double CARB_LARGE_G = 150;
    /** Hit band: within this many mg/dL ... */
    private static final double HIT_ABS_MGDL = 20;
    /** ... or this fraction of the actual value, whichever is larger. */
    private static final double HIT_REL = 0.2;
    /**
     * Largest unexplained CGM trend carried into the forecast [mmol/L per min]. A measured
     * difference beyond this is sensor noise rather than physiology; the same ceiling the Hovorka
     * path uses ({@code CgmDeviationModel.MAX_DEVIATION_MMOL_PER_MIN}).
     */
    public static final double MAX_TREND_DEVIATION_MMOL_PER_MIN = 0.15;
    /** Minutes over which the model's own slope at the anchor is measured, for the deviation. */
    public static final int SLOPE_WINDOW_MIN = 10;
    /**
     * Start of the late post-exercise window, measured from the end of the activity [h]. Glucose
     * requirement after 45 min of afternoon exercise rises in two phases: during and just after it,
     * and again from 7 to 11 h afterwards (McMahon et al., J Clin Endocrinol Metab 2007,
     * doi:10.1210/jc.2006-2263, 9 adolescents, clamped for 18 h). A single decaying tail cannot
     * represent that, and extending its half-life would wrongly raise the effect through the 2-6 h
     * gap where the same study found requirement back at rest levels.
     */
    public static final double WALK_LATE_START_H = 7;
    /** End of the late post-exercise window, measured from the end of the activity [h]. */
    public static final double WALK_LATE_END_H = 11;
    /** Session length the late-window rate is quoted for [min]: the length both studies used. */
    public static final double WALK_LATE_REFERENCE_MIN = 45;
    /**
     * Most the late window may be scaled up for a long session. The evidence covers 45-60 min
     * sessions only, so the term grows with session length but stops at twice the studied one
     * rather than extrapolating a three-hour ride.
     */
    public static final double WALK_LATE_MAX_SCALE = 2.0;
    /** Start of the dawn window on the user's own clock [hour of day]. */
    public static final int DAWN_START_H = 0;
    /** End of the dawn window on the user's own clock [hour of day]. */
    public static final int DAWN_END_H = 10;

    private EmpiricalTwinEngine() {}

    /** One forecast point. */
    public record Point(int minute, double mmol) {}

    /**
     * 4-hour forecast from {@code anchorEpochMs} in 5-min steps.
     *
     * @return points at 0, 5, ... 240 min; empty when there is no CGM value to start from
     */
    public static List<Point> forecast(long anchorEpochMs, List<Reading> readings,
                                       List<EmpiricalEvent> events, EmpiricalTwinParams p) {
        return forecast(anchorEpochMs, readings, events, p, KNOWN_AHEAD_MIN);
    }

    /**
     * As {@link #forecast(long, List, List, EmpiricalTwinParams)}, counting events logged up to
     * {@code knownAheadMin} after the anchor. The 20 min default models a retrospective check (only
     * what was known at the time); a live what-if forecast passes {@link #HORIZON_MIN} so planned
     * meals and doses ahead of now shape the path, as they do the Hovorka one.
     */
    public static List<Point> forecast(long anchorEpochMs, List<Reading> readings,
                                       List<EmpiricalEvent> events, EmpiricalTwinParams p,
                                       double knownAheadMin) {
        return forecast(anchorEpochMs, readings, events, p, knownAheadMin, Double.NaN);
    }

    /**
     * As {@link #forecast(long, List, List, EmpiricalTwinParams, double)}, carrying the part of the
     * measured CGM trend that the logged events do not explain.
     *
     * <p>Without it the path steps forward from one CGM value using logged events alone, so a fall
     * with nothing logged reads flat: the model assumes whatever is moving glucose stops at the
     * anchor. The carried rate is {@code observedTrend - the model's own slope over the first
     * {@value #SLOPE_WINDOW_MIN} min}, so a rise a logged meal already explains adds nothing twice.
     * It is clamped to {@value #MAX_TREND_DEVIATION_MMOL_PER_MIN} mmol/L per min and fades linearly
     * to 0 over {@code p.trendDecayMin()}; with that 0, or an unknown trend, the forecast is
     * unchanged. Same idea as the Hovorka path's {@code CgmDeviationModel} and the deviation /
     * unannounced-meal term of OpenAPS oref0.</p>
     *
     * <p>Unlike the Hovorka path, falls are carried as well as rises: a missed fall toward
     * hypoglycaemia is the gap this term exists to close, and carrying rises alone would leave it
     * open while biasing every other forecast upward.</p>
     *
     * @param observedTrendMmolPerMin the measured CGM trend [mmol/L per min]; NaN when unknown
     */
    public static List<Point> forecast(long anchorEpochMs, List<Reading> readings,
                                       List<EmpiricalEvent> events, EmpiricalTwinParams p,
                                       double knownAheadMin, double observedTrendMmolPerMin) {
        List<Point> base = path(anchorEpochMs, readings, events, p, knownAheadMin, 0);
        if (base.size() < 2 || p.trendDecayMin() <= 0) return base;
        double deviation = trendDeviation(observedTrendMmolPerMin, modelSlopeMmolPerMin(base));
        if (deviation == 0) return base;
        return path(anchorEpochMs, readings, events, p, knownAheadMin, deviation * MGDL_PER_MMOL);
    }

    /**
     * The unexplained rate [mmol/L per min]: the measured trend less the model's own slope, both
     * clamped to {@value #MAX_TREND_DEVIATION_MMOL_PER_MIN}. 0 when either is unknown (not finite).
     */
    public static double trendDeviation(double observedTrendMmolPerMin, double modelSlopeMmolPerMin) {
        if (!Double.isFinite(observedTrendMmolPerMin) || !Double.isFinite(modelSlopeMmolPerMin)) return 0;
        double trend = clamp(observedTrendMmolPerMin, MAX_TREND_DEVIATION_MMOL_PER_MIN);
        return clamp(trend - modelSlopeMmolPerMin, MAX_TREND_DEVIATION_MMOL_PER_MIN);
    }

    /** The model's own slope over the first {@value #SLOPE_WINDOW_MIN} min of a path [mmol/L per min]. */
    private static double modelSlopeMmolPerMin(List<Point> path) {
        int i = Math.min(SLOPE_WINDOW_MIN / STEP_MIN, path.size() - 1);
        return (path.get(i).mmol() - path.get(0).mmol()) / path.get(i).minute();
    }

    /**
     * Weight of the carried deviation over the step ending at {@code minute}: 1 at the anchor,
     * falling linearly to 0 at {@code decayMin}, measured at the step's midpoint.
     */
    private static double trendWeight(int minute, double decayMin) {
        if (decayMin <= 0) return 0;
        return Math.max(0, 1 - (minute - STEP_MIN / 2.0) / decayMin);
    }

    private static double clamp(double v, double limit) {
        return Math.max(-limit, Math.min(limit, v));
    }

    /** The stepped path, adding {@code deviationMgdlPerMin} of unexplained rate on top. */
    private static List<Point> path(long anchorEpochMs, List<Reading> readings,
                                    List<EmpiricalEvent> events, EmpiricalTwinParams p,
                                    double knownAheadMin, double deviationMgdlPerMin) {
        List<Reading> cgm = sorted(readings);
        double t0 = minutes(anchorEpochMs);
        Double start = startMgdl(cgm, t0);
        if (start == null) return List.of();

        List<EmpiricalEvent> known = new ArrayList<>();
        List<EmpiricalEvent> walks = new ArrayList<>();
        for (EmpiricalEvent e : events) {
            if (minutes(e.epochMs()) > t0 + knownAheadMin) continue;
            switch (e.type()) {
                case WALK -> { if (e.endEpochMs() != null) walks.add(e); }
                case INSULIN, MEAL, FAST, ALCOHOL -> known.add(e);
                case BASAL, HEAT -> { }
            }
        }
        known.sort(Comparator.comparingLong(EmpiricalEvent::epochMs));

        List<Point> out = new ArrayList<>(HORIZON_MIN / STEP_MIN + 1);
        double g = start;
        out.add(new Point(0, g / MGDL_PER_MMOL));
        for (int dt = STEP_MIN; dt <= HORIZON_MIN; dt += STEP_MIN) {
            double tA = t0 + dt - STEP_MIN, tB = t0 + dt, mid = tA + STEP_MIN / 2.0;
            // insulin-sensitivity multiplier during/after walks (walkBoost = 1 -> off)
            double sens = 1 + (p.walkBoost() - 1) * walkFactor(mid, walks, p.walkTail());

            g += (p.drift() + p.driftDawn() * dawnFactor(mid)) * STEP_MIN / 60.0;
            // whatever the logged events do not explain, fading out over trendDecayMin
            g += deviationMgdlPerMin * trendWeight(dt, p.trendDecayMin()) * STEP_MIN;
            // muscles using glucose directly while walking, fading over walkDropTail h afterwards
            g -= p.walkDrop() * walkFactor(mid, walks, p.walkDropTail()) * STEP_MIN / 60.0;
            // the second, delayed phase: 7-11 h after the session ended
            g -= p.walkLateDrop() * lateWalkFactor(mid, walks) * STEP_MIN / 60.0;

            for (EmpiricalEvent e : known) {
                double te = minutes(e.epochMs());
                double xA = Math.max(0, tA - te), xB = tB - te;
                if (xB <= 0) continue;
                switch (e.type()) {
                    case INSULIN -> {
                        double units = e.amount() <= 1 ? e.amount() * p.oneU() : e.amount();
                        g -= p.isf() * units * (insAct(xB, p) - insAct(xA, p)) * sens;
                    }
                    case MEAL -> {
                        double slow = Boolean.TRUE.equals(e.fat()) ? p.fatSlow() : 0;
                        double gr = giRatio(GI_REF_MEAL, e.gi());
                        // A very large carb load empties the stomach more slowly, so its peak sits later
                        double k = (Boolean.TRUE.equals(e.fruit()) ? p.kFruit() : p.kMeal())
                                * Math.pow(gr, p.giPow())
                                * (1 + p.carbSizeSlow() * largeCarbExcess(e.amount()));
                        double cr = p.crAt(e.localHour());
                        g += (p.isf() / cr) * e.amount() * Math.pow(1 / gr, p.giMag())
                                * carbSizeFactor(e.amount(), p)
                                * ((1 - slow) * (carbAbs(xB, k) - carbAbs(xA, k))
                                + slow * (carbAbs(xB, p.kSlow()) - carbAbs(xA, p.kSlow())));
                        // Glucose the fat itself carries, beyond the meal's carbs: all of it on the
                        // slow curve, which is where the late hyperglycaemia sits.
                        double fatCarbs = fatCarbEquivalent(e, p);
                        if (fatCarbs > 0) {
                            g += (p.isf() / cr) * fatCarbs
                                    * (carbAbs(xB, p.kSlow()) - carbAbs(xA, p.kSlow()));
                        }
                    }
                    case FAST -> {
                        double gr = giRatio(GI_REF_FAST, e.gi());
                        double k = p.kFast() * Math.pow(gr, p.giPow());
                        g += p.csf() * e.amount() * Math.pow(1 / gr, p.giMag()) * (carbAbs(xB, k) - carbAbs(xA, k));
                    }
                    case ALCOHOL -> g -= p.alcDrop() * p.alcScale() * e.amount()
                            * (alcCurve(xB, p) - alcCurve(xA, p));
                    default -> { }
                }
            }
            out.add(new Point(dt, g / MGDL_PER_MMOL));
        }
        return out;
    }

    /**
     * CGM value at {@code epochMs} by linear interpolation [mmol/L]; {@code null} outside the
     * readings or inside a gap longer than 50 min.
     */
    public static Double actualAt(List<Reading> readings, long epochMs) {
        Double mgdl = interpolateMgdl(sorted(readings), minutes(epochMs));
        return mgdl == null ? null : mgdl / MGDL_PER_MMOL;
    }

    /**
     * Evaluation anchors: every distinct logged time of an insulin, meal or fast-sugar event,
     * ascending.
     */
    public static List<Long> anchors(List<EmpiricalEvent> events) {
        TreeSet<Long> out = new TreeSet<>();
        for (EmpiricalEvent e : events) {
            switch (e.type()) {
                case INSULIN, MEAL, FAST -> out.add(e.epochMs());
                default -> { }
            }
        }
        return List.copyOf(out);
    }

    /** A check is a hit when the forecast is within max(20 mg/dL, 20% of actual) of the CGM value. */
    public static boolean isHit(double predictedMmol, double actualMmol) {
        double actualMgdl = actualMmol * MGDL_PER_MMOL;
        return Math.abs(predictedMmol - actualMmol) * MGDL_PER_MMOL <= Math.max(HIT_ABS_MGDL, HIT_REL * actualMgdl);
    }

    // -- Curves ------------------------------------------------------------------

    /** Fraction of a rapid-insulin dose that has acted by {@code x} min (exponential IOB curve). */
    private static double insAct(double x, EmpiricalTwinParams p) {
        return 1 - iobFraction(x, p.dia(), p.peak());
    }

    private static double iobFraction(double t, double td, double peak) {
        if (t <= 0) return 1;
        if (t >= td) return 0;
        double tp = Math.min(peak, td / 2 - 1);
        double tau = tp * (1 - tp / td) / (1 - 2 * tp / td);
        double a = 2 * tau / td;
        double s = 1 / (1 - a + (1 + a) * Math.exp(-td / tau));
        return 1 - s * (1 - a) * ((t * t / (tau * td * (1 - a)) - t / tau - 1) * Math.exp(-t / tau) + 1);
    }

    /**
     * 1 inside the dawn window, 0 outside it, for a time in minutes on the model's clock.
     *
     * <p>Over 4193 days of closed-loop data, basal insulin need was high between
     * {@value #DAWN_START_H}:00 and {@value #DAWN_END_H}:00 and low for the rest of the day
     * (Karakus et al., J Diabetes Sci Technol 2024, doi:10.1177/19322968221106194), consistent with
     * the dawn and reverse-dawn phenomena. The empirical twin otherwise assumes basal holds glucose
     * flat, so an overnight forecast reads flat through the hours when need is highest.</p>
     *
     * <p>The model's clock is the user's own wall clock: {@code EmpiricalEventMapper.epochMs} puts
     * local wall time onto a UTC clock, so the hour read off it is the local hour. A caller that
     * passes true UTC epochs instead - the golden fixtures do - gets the wrong hour here, which is
     * harmless only while {@code driftDawn} is 0.</p>
     */
    public static double dawnFactor(double minutesOnTheModelClock) {
        double hour = Math.floorMod((long) Math.floor(minutesOnTheModelClock / 60), 24L);
        return hour >= DAWN_START_H && hour < DAWN_END_H ? 1 : 0;
    }

    /**
     * The carb equivalent of a meal's fat [g], 0 when the meal records no fat weight or the term is
     * off. The fatty flag alone only splits the carbs onto the slow curve; it is the weight of fat
     * that says how much extra glucose arrives.
     */
    public static double fatCarbEquivalent(EmpiricalEvent e, EmpiricalTwinParams p) {
        if (e.fatGrams() == null || !Double.isFinite(e.fatGrams()) || e.fatGrams() <= 0) return 0;
        return e.fatGrams() * p.fatCarbEquiv();
    }

    /**
     * How far a meal of {@code grams} is into the large end of the range: 0 at
     * {@link #CARB_LARGE_REF_G} and below, rising linearly to 1 at {@link #CARB_LARGE_G} and
     * holding there.
     */
    public static double largeCarbExcess(double grams) {
        if (!Double.isFinite(grams)) return 0;
        return clamp01((grams - CARB_LARGE_REF_G) / (CARB_LARGE_G - CARB_LARGE_REF_G));
    }

    /**
     * How far a meal of {@code grams} is into the small end of the range: 0 at
     * {@link #CARB_SMALL_REF_G} and above, rising linearly to 1 at {@link #CARB_SMALL_G} and
     * holding there.
     */
    public static double smallCarbExcess(double grams) {
        if (!Double.isFinite(grams)) return 0;
        return clamp01((CARB_SMALL_REF_G - grams) / (CARB_SMALL_REF_G - CARB_SMALL_G));
    }

    /**
     * What a meal of {@code grams} raises glucose by, per gram, relative to the middle of the
     * range: 1 between {@link #CARB_SMALL_REF_G} and {@link #CARB_LARGE_REF_G}, up to
     * {@code 1 + carbSizeMag} at either end. Exactly 1 whenever {@code carbSizeMag} is 0, which
     * keeps the carb term linear in quantity as the v2.4 reference has it.
     */
    public static double carbSizeFactor(double grams, EmpiricalTwinParams p) {
        if (p.carbSizeMag() <= 0) return 1;
        return 1 + p.carbSizeMag() * Math.max(smallCarbExcess(grams), largeCarbExcess(grams));
    }

    private static double clamp01(double v) {
        return Math.min(1, Math.max(0, v));
    }

    /** Gamma(2) carb absorption: fraction absorbed by {@code x} min, absorption rate peaking at {@code k}. */
    private static double carbAbs(double x, double k) {
        return x <= 0 ? 0 : 1 - (1 + x / k) * Math.exp(-x / k);
    }

    /**
     * Alcohol's effect, spread linearly from {@code alcDelayH} to
     * {@code alcDelayH + alcSpreadH} after the drink: 2 to 10 h in the v2.4 reference, and 11 to
     * 15 h in a live forecast, where the only controlled study found it.
     */
    private static double alcCurve(double x, EmpiricalTwinParams p) {
        double start = p.alcDelayH() * 60, spread = Math.max(1e-9, p.alcSpreadH() * 60);
        return Math.min(1, Math.max(0, (x - start) / spread));
    }

    private static double giRatio(double reference, Double gi) {
        return gi == null || gi == 0 ? 1 : reference / gi;
    }

    /** 1 while any started walk is under way, fading linearly to 0 over {@code tailHours} after it ends. */
    private static double walkFactor(double t, List<EmpiricalEvent> walks, double tailHours) {
        double factor = 0;
        for (EmpiricalEvent w : walks) {
            if (minutes(w.epochMs()) > t) continue;
            double end = minutes(w.endEpochMs());
            double f = t <= end ? 1 : Math.max(0, 1 - (t - end) / 60 / Math.max(0.01, tailHours));
            factor = Math.max(factor, f);
        }
        return factor;
    }

    /**
     * Weight of the late post-exercise phase at {@code t}: the session-length scale of any walk
     * whose late window ({@link #WALK_LATE_START_H} to {@link #WALK_LATE_END_H} hours after it
     * ended) contains {@code t}, and 0 outside every such window.
     *
     * <p>The scale is the session's length over {@link #WALK_LATE_REFERENCE_MIN}, capped at
     * {@link #WALK_LATE_MAX_SCALE}, so a 20-minute stroll carries less of the late phase than the
     * 45-minute session the studies measured. Type and intensity are not read: the model has one
     * activity term, fitted on walks, and every logged activity maps to it.</p>
     */
    public static double lateWalkFactor(double t, List<EmpiricalEvent> walks) {
        double factor = 0;
        for (EmpiricalEvent w : walks) {
            if (w.endEpochMs() == null) continue;
            double start = minutes(w.epochMs()), end = minutes(w.endEpochMs());
            double since = t - end;
            if (since < WALK_LATE_START_H * 60 || since > WALK_LATE_END_H * 60) continue;
            double scale = Math.min(WALK_LATE_MAX_SCALE, Math.max(0, end - start) / WALK_LATE_REFERENCE_MIN);
            factor = Math.max(factor, scale);
        }
        return factor;
    }

    // -- CGM ---------------------------------------------------------------------

    private static Double startMgdl(List<Reading> cgm, double t0) {
        Double g0 = interpolateMgdl(cgm, t0);
        if (g0 != null || cgm.isEmpty()) return g0;
        Reading last = cgm.get(cgm.size() - 1);
        double lastT = minutes(last.epochMs());
        return t0 > lastT && t0 - lastT <= MAX_STALE_MIN ? last.mmol() * MGDL_PER_MMOL : null;
    }

    private static Double interpolateMgdl(List<Reading> cgm, double t) {
        if (cgm.isEmpty()) return null;
        if (t < minutes(cgm.get(0).epochMs()) || t > minutes(cgm.get(cgm.size() - 1).epochMs())) return null;
        for (int i = 0; i < cgm.size() - 1; i++) {
            double ta = minutes(cgm.get(i).epochMs()), tb = minutes(cgm.get(i + 1).epochMs());
            if (t < ta || t > tb) continue;
            if (tb - ta > MAX_GAP_MIN) return null;
            double ga = cgm.get(i).mmol() * MGDL_PER_MMOL, gb = cgm.get(i + 1).mmol() * MGDL_PER_MMOL;
            return tb == ta ? ga : ga + (gb - ga) * (t - ta) / (tb - ta);
        }
        return cgm.size() == 1 ? cgm.get(0).mmol() * MGDL_PER_MMOL : null;
    }

    private static List<Reading> sorted(List<Reading> readings) {
        List<Reading> cgm = new ArrayList<>(readings);
        cgm.sort(Comparator.comparingLong(Reading::epochMs));
        return cgm;
    }

    private static double minutes(long epochMs) {
        return epochMs / 60_000.0;
    }
}
