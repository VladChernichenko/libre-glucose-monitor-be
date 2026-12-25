package che.glucosemonitorbe.hovorka;

/**
 * Turns a normalized activity intensity {@code a(t) ∈ [0,1]} into the two coupled effects exercise has
 * on glucose dynamics, from a single intensity:
 *
 * <ul>
 *   <li><b>Insulin-sensitivity amplification</b> - insulin action is scaled by
 *       {@code (1 + gainInsulin*aSens)}. This carries a <b>post-exercise tail</b>: sensitivity stays
 *       elevated after activity ends, decaying with a configurable half-life (a leading cause of
 *       delayed post-exercise hypoglycemia).</li>
 *   <li><b>Insulin-independent uptake</b> - a first-order glucose clearance {@code gainIndep*aInst}
 *       [per min] that acts on the <em>instantaneous</em> intensity only (contraction-mediated uptake
 *       during exercise), so a drop occurs even when IOB ≈ 0.</li>
 *   <li><b>A delayed second phase</b> - sensitivity rises again 7-11 h after the session ends, which
 *       the decaying tail cannot represent. It is supplied per minute by
 *       {@link ActivityProvider#lateIntensityAt} rather than held in the reservoir, so nothing has
 *       to be warm-started 11 h before the forecast.</li>
 * </ul>
 *
 * <p>Stateful: the tail is a reservoir that charges to the current intensity and decays each minute.
 * One instance per prediction run. Pure math, no Spring - unit-testable.</p>
 */
public final class ActivityModulation {

    /** Insulin-action multiplier at full (tailed) intensity: {@code 1 + GAIN_INSULIN} at aSens = 1. */
    public static final double GAIN_INSULIN = 1.0;
    /** Insulin-independent glucose clearance [per min] at full instantaneous intensity (small by design). */
    public static final double GAIN_INDEP = 0.005;
    /** Half-life of the post-exercise sensitivity tail [min]. */
    public static final double TAIL_HALF_LIFE_MIN = 120.0;
    /** How far before "now" to warm-start the tail reservoir from prior activity [min] (~3 half-lives). */
    public static final int WARMUP_MINUTES = 360;

    /**
     * Start of the late post-exercise window, from the end of the session [min]. Glucose requirement
     * after 45 min of afternoon exercise rises in two phases: during and just after it, and again
     * from 7 to 11 h afterwards (McMahon et al., J Clin Endocrinol Metab 2007,
     * doi:10.1210/jc.2006-2263, 9 adolescents, clamped for 18 h). The sensitivity tail below cannot
     * represent that: at 7 h a 120-min half-life leaves 8.8% of it and at 11 h 2.2%, and lengthening
     * the half-life would instead raise the effect through the 2-6 h gap where the same study found
     * requirement back at rest levels.
     */
    public static final double LATE_START_MIN = 7 * 60;
    /** End of the late post-exercise window, from the end of the session [min]. */
    public static final double LATE_END_MIN = 11 * 60;
    /** Session length the late window is quoted for [min]: the length both studies used. */
    public static final double LATE_REFERENCE_MIN = 45;
    /**
     * Most the late window may be scaled up for a long session. The evidence covers 45-60 min
     * sessions only, so the term grows with session length but stops at twice the studied one.
     */
    public static final double LATE_MAX_SCALE = 2.0;
    /**
     * The late phase's share of the insulin-sensitivity gain. Taplin et al., J Pediatr 2010
     * (doi:10.1016/j.jpeds.2010.06.004) randomised 16 youth after 60 min of exercise: overnight
     * glucose nadir 127 mg/dL untreated against 172 mg/dL with a 20% basal reduction for 6 h, so the
     * late effect the reduction was offsetting is roughly half the acute one this model gives a full
     * gain to. Taplin studied children on pumps; re-fit before trusting the figure.
     */
    public static final double LATE_GAIN_SHARE = 0.5;

    private final double gainInsulin;
    private final double gainIndep;
    private final double decayPerMin;
    private double reservoir = 0.0;

    public ActivityModulation() {
        this(GAIN_INSULIN, GAIN_INDEP, TAIL_HALF_LIFE_MIN);
    }

    public ActivityModulation(double gainInsulin, double gainIndep, double tailHalfLifeMin) {
        this.gainInsulin = gainInsulin;
        this.gainIndep = gainIndep;
        this.decayPerMin = Math.pow(0.5, 1.0 / tailHalfLifeMin);
    }

    /** Clamp a raw intensity into {@code [0,1]}; NaN -> 0. */
    public static double clampIntensity(double a) {
        if (Double.isNaN(a)) return 0.0;
        return Math.max(0.0, Math.min(1.0, a));
    }

    /**
     * Advance the post-exercise tail reservoir by one minute with the given instantaneous intensity and
     * return the effective sensitivity intensity: the reservoir tracks activity while it happens, then
     * decays with the configured half-life once it stops.
     */
    public double stepSensitivity(double aInst) {
        reservoir = Math.max(reservoir * decayPerMin, clampIntensity(aInst));
        return reservoir;
    }

    /** Multiplier applied to the insulin effect for a (tailed) sensitivity intensity {@code aSens}. */
    public double insulinSensitivityFactor(double aSens) {
        return insulinSensitivityFactor(aSens, 0.0);
    }

    /**
     * As {@link #insulinSensitivityFactor(double)}, plus the late post-exercise phase: the
     * delayed window carries {@link #LATE_GAIN_SHARE} of the gain at its own intensity
     * {@code aLate}. The two add, because by 7 h the decaying tail is all but gone; {@code aLate}
     * of 0 leaves the factor exactly as it was.
     */
    public double insulinSensitivityFactor(double aSens, double aLate) {
        double intensity = clampIntensity(aSens) + LATE_GAIN_SHARE * clampIntensity(aLate);
        return 1.0 + gainInsulin * Math.min(1.0 + LATE_GAIN_SHARE, intensity);
    }

    /** Insulin-independent fractional glucose clearance [per min] for the instantaneous intensity. */
    public double uptakeRate(double aInst) {
        return gainIndep * clampIntensity(aInst);
    }
}
