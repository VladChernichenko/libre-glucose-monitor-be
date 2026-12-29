package che.glucosemonitorbe.hovorka.learning;

import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.domain.RescueCarbProfile;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.ActivityGains;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import che.glucosemonitorbe.hovorka.ProteinGluconeogenesis;
import che.glucosemonitorbe.hovorka.learning.food.FoodFactorBlend;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Replays the Hovorka predictor over a user's own history to produce {@link AnchorSample}s for
 * calibration. This is the main-source, DB-driven counterpart of the offline
 * {@code BacktestHarness}: open-loop, at each anchor {@code t0} it feeds the predictor the inputs it
 * would have had plus the meals/boluses that actually occurred over the horizon, then compares the
 * predicted curve to the real CGM trace.
 *
 * <h3>Cost control</h3>
 * <p>The optimiser evaluates {@link #replay(TwinScales)} many times, so the per-anchor input
 * assembly (history windows, regime, CGM trend) is done <b>once</b> in the
 * constructor; each replay only re-runs the ODE with freshly scaled parameters. Anchors are strided
 * and capped ({@link Config#maxAnchors}) to keep a full calibration well under a second.</p>
 */
public final class PredictionReplayEngine implements AnchorSampleSource {

    private static final long BASAL_LOOKBACK_MS =
            che.glucosemonitorbe.hovorka.BasalInsulinResolver.LOOKBACK_HOURS * 3600_000L;

    /**
     * Lowest reading at dose time for a labelled correction to count as one [mmol/L]. A "correction"
     * taken near target is, in practice, a meal bolus whose carbs were never logged.
     */
    public static final double MIN_CORRECTION_GLUCOSE_MMOL = 8.0;

    /** Minutes of CGM history the anchor trend is taken over. */
    private static final int TREND_WINDOW_MIN = 15;

    // Reliable events (see reliableEvent): how long a dose or meal counts as acting on an anchor,
    // how long activity disturbs it, how far a meal's separate bolus may sit, the longest sensor gap.
    private static final long ACTIVE_MS = 3 * 3600_000L;
    private static final long ACTIVITY_LOOKBACK_MS = 6 * 3600_000L;
    private static final long MEAL_BOLUS_TOLERANCE_MS = 30 * 60_000L;
    private static final long MAX_CGM_GAP_MS = 20 * 60_000L;

    /** CGM reading in the replay window. */
    public record Reading(long epochMs, double mmol) {}

    /**
     * A logged event (meal and/or bolus, or a long-acting basal note).
     *
     * <p>{@code rescue} marks a fast-acting hypo treatment. It has to travel with the event: the
     * replay engine only ever sees this flattened form, never the {@code Note} it came from, so
     * without it a 15 g dextrose tablet was replayed on the user's 240-minute mixed-meal curve. The
     * fit then met a sharp real glucose rise it could not explain and absorbed the error into
     * {@code agScale}/{@code isfScale} - parameters that go on to shape <em>every</em> prediction
     * for that user.
     *
     * <p>{@code gi} is the meal's estimated glycemic index, 0 when the note carries none. Like the
     * macros it has to travel on the event, or a logged low-GI meal is replayed at the default GI
     * while the live forecast absorbs it at its own.
     *
     * <p>{@code correction} marks a bolus the user logged as a correction (no carbs). Only such
     * doses, taken at a high reading, are trusted to identify insulin sensitivity - see
     * {@link Regime#CORRECTION}. {@code insulinCode} is the catalog code of the insulin the dose
     * was, or null when the note does not record one. {@code activityMin} is non-null for a logged
     * activity: its duration, 0 when unrecorded. It only marks anchors, the predictor never reads it.
     */
    public record Event(long epochMs, double carbs, double insulin, boolean longActing,
                        double protein, double fat, double fiber, boolean rescue, double gi,
                        boolean correction, String insulinCode,
                        List<FoodShare> foodShares, Integer activityMin) {

        /** An event that is not an activity. */
        public Event(long epochMs, double carbs, double insulin, boolean longActing,
                     double protein, double fat, double fiber, boolean rescue, double gi,
                     boolean correction, String insulinCode, List<FoodShare> foodShares) {
            this(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, gi,
                    correction, insulinCode, foodShares, null);
        }

        /** An event with no food shares. */
        public Event(long epochMs, double carbs, double insulin, boolean longActing,
                     double protein, double fat, double fiber, boolean rescue, double gi,
                     boolean correction, String insulinCode) {
            this(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, gi,
                    correction, insulinCode, List.of());
        }

        /** An event that is not a labelled correction and records no insulin code. */
        public Event(long epochMs, double carbs, double insulin, boolean longActing,
                     double protein, double fat, double fiber, boolean rescue, double gi) {
            this(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, gi, false, null);
        }

        /** An event with no glycemic-index estimate. */
        public Event(long epochMs, double carbs, double insulin, boolean longActing,
                     double protein, double fat, double fiber, boolean rescue) {
            this(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, 0.0);
        }

        /**
         * Non-rescue event. For sources with no notion of a hypo treatment - the HUPA-UCM and
         * AZT1D public datasets - where "not a rescue" is a fact about the data, not a default.
         */
        public Event(long epochMs, double carbs, double insulin, boolean longActing,
                     double protein, double fat, double fiber) {
            this(epochMs, carbs, insulin, longActing, protein, fat, fiber, false, 0.0);
        }

        /** The same event as the live path sees it with nutrition-aware prediction switched off:
         *  no macros and no food shares, as the live path sets none then. */
        public Event withoutNutrition() {
            return new Event(epochMs, carbs, insulin, longActing, 0.0, 0.0, 0.0, rescue, 0.0,
                    correction, insulinCode, List.of(), activityMin);
        }

        /** The same event, marked as a bolus the user logged as a correction. */
        public Event asCorrection() {
            return new Event(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, gi,
                    true, insulinCode, foodShares, activityMin);
        }

        /** The same event, recording which insulin the dose was. */
        public Event withInsulinCode(String code) {
            return new Event(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, gi,
                    correction, code, foodShares, activityMin);
        }

        /** The same event, recording which foods (and how many carbs of each) the meal was. */
        public Event withFoodShares(List<FoodShare> shares) {
            return new Event(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, gi,
                    correction, insulinCode, shares == null ? List.of() : shares, activityMin);
        }

        /** The same event, recording that it was physical activity of this many minutes. */
        public Event asActivity(int minutes) {
            return new Event(epochMs, carbs, insulin, longActing, protein, fat, fiber, rescue, gi,
                    correction, insulinCode, foodShares, minutes);
        }
    }

    /** Replay configuration. */
    public static final class Config {
        /** Prediction horizon per anchor [min]. Shorter than the live 4-8 h path keeps the fit fast
         *  and focused on the well-identified early curve. */
        public int    horizonMin      = 120;
        /** Minutes between anchors. Coarser than the live 5-min cadence - anchors are highly
         *  correlated, so a dense stride adds cost without information. */
        public int    strideMin       = 30;
        /** CGM alignment tolerance when matching an anchor or horizon to a reading [ms]. */
        public long   alignToleranceMs = 300_000; // ±5 min
        /** Hard cap on anchors; if the window yields more they are evenly subsampled. */
        public int    maxAnchors      = 250;
        /**
         * Add the delayed protein glucose, through the same {@link ProteinGluconeogenesis} the live
         * forecast uses (protein only - fat acts through the ileal brake, not as carbs).
         */
        public boolean fpuEquiv       = true;
        /** Duration of action of the user's long-acting insulin [hours] (mirrors the live forecast). */
        public double basalDurationHours = che.glucosemonitorbe.hovorka.BasalInsulinResolver.DEFAULT_DURATION_HOURS;
        /**
         * Resolves a dose's action curve from the insulin code its event carries, so a dose taken on
         * an earlier insulin replays on that insulin's curve. Null = every dose uses the engine's
         * single {@code rapidIob} (sources with one insulin throughout).
         */
        public java.util.function.Function<String, RapidInsulinIobParameters> curveByCode = null;
        /** Horizons (min) to emit samples at - must be a subset of the model's emission schedule. */
        public int[]  sampleHorizons  = {30, 60, 90, 120};
        /** Per-food speed/strength factors applied to every meal's food shares; empty = none. */
        public Map<String, FoodFactor> foodFactors = Map.of();
    }

    private final HovorkaGlucosePredictionService predictor;
    private final HovorkaParameters baseParams;
    private final RapidInsulinIobParameters rapidIob;
    private final UserSettingsDTO settings;
    private final UUID userId;
    private final Config cfg;
    private final che.glucosemonitorbe.hovorka.ActivityProvider activityProvider;
    /**
     * The user's UTC offset, defining the clock every replayed timestamp lives on.
     *
     * <p>Anchors are built on the user's <b>local wall clock</b>, because the replay drives the same
     * {@link HovorkaGlucosePredictionService} the live dashboard drives, and the live path is fed the
     * client's local wall time. Running the replay on UTC instead made the fitted
     * {@link AnchorSample#hourOfDay()} a UTC hour while {@code DigitalTwinResidualProvider} applies
     * the grid at a local hour - shifting every learned time-of-day correction by this offset.</p>
     */
    private final java.time.ZoneId userZone;

    private final long[] cgmT;
    private final double[] cgmG;
    private final List<AnchorContext> anchors;
    /** Events sorted by time, kept so an anchor can be assembled at any instant (see {@link #replayAt}). */
    private final List<Event> sortedEvents;

    /** Per-anchor inputs, assembled once (scale-independent). */
    private record AnchorContext(
            double g0, LocalDateTime now,
            List<CarbsEntry> carbs, List<InsulinDose> insulin, List<String> insulinCodes,
            List<Note> longActing, Regime regime, HovorkaParameters params, double trend,
            MealWindow window, Long eventMs) {}

    /**
     * @param predicted  a predictor wired with {@link PredictionResidualProvider#NONE} (raw model)
     * @param baseParams the user's base parameters <b>without</b> any twin overlay
     * @param rapidIob   the user's rapid-insulin IOB parameters (fetched once, reused per anchor)
     * @param settings   the user's settings snapshot (fetched once, reused per anchor)
     * @param userId     user id (passed through to IOB/ISF-window resolution)
     * @param cgm        CGM readings across the window (any order)
     * @param events     logged events across the window (any order)
     */
    public PredictionReplayEngine(HovorkaGlucosePredictionService predicted, HovorkaParameters baseParams,
                                  RapidInsulinIobParameters rapidIob, UserSettingsDTO settings,
                                  UUID userId, List<Reading> cgm, List<Event> events, Config cfg) {
        this(predicted, baseParams, rapidIob, settings, userId, cgm, events, cfg,
                che.glucosemonitorbe.hovorka.ActivityProvider.NONE, java.time.ZoneOffset.UTC);
    }

    /** As above, but with an {@link che.glucosemonitorbe.hovorka.ActivityProvider} so the replayed
     *  predictions account for logged activity (NONE = the un-modulated model). */
    public PredictionReplayEngine(HovorkaGlucosePredictionService predicted, HovorkaParameters baseParams,
                                  RapidInsulinIobParameters rapidIob, UserSettingsDTO settings,
                                  UUID userId, List<Reading> cgm, List<Event> events, Config cfg,
                                  che.glucosemonitorbe.hovorka.ActivityProvider activityProvider) {
        this(predicted, baseParams, rapidIob, settings, userId, cgm, events, cfg,
                activityProvider, java.time.ZoneOffset.UTC);
    }

    /** Replay on the user's local clock (see {@link #userZone}); NONE activity provider. */
    public PredictionReplayEngine(HovorkaGlucosePredictionService predicted, HovorkaParameters baseParams,
                                  RapidInsulinIobParameters rapidIob, UserSettingsDTO settings,
                                  UUID userId, List<Reading> cgm, List<Event> events, Config cfg,
                                  java.time.ZoneId userZone) {
        this(predicted, baseParams, rapidIob, settings, userId, cgm, events, cfg,
                che.glucosemonitorbe.hovorka.ActivityProvider.NONE, userZone);
    }

    /** Full form: activity provider and the user's UTC offset. */
    public PredictionReplayEngine(HovorkaGlucosePredictionService predicted, HovorkaParameters baseParams,
                                  RapidInsulinIobParameters rapidIob, UserSettingsDTO settings,
                                  UUID userId, List<Reading> cgm, List<Event> events, Config cfg,
                                  che.glucosemonitorbe.hovorka.ActivityProvider activityProvider,
                                  java.time.ZoneId userZone) {
        this.userZone = userZone;
        this.predictor = predicted;
        this.baseParams = baseParams;
        this.rapidIob = rapidIob;
        this.settings = settings;
        this.userId = userId;
        this.cfg = cfg;
        this.activityProvider = activityProvider;

        List<Reading> sorted = new ArrayList<>(cgm);
        sorted.sort((a, b) -> Long.compare(a.epochMs(), b.epochMs()));
        this.cgmT = sorted.stream().mapToLong(Reading::epochMs).toArray();
        this.cgmG = sorted.stream().mapToDouble(Reading::mmol).toArray();

        List<Event> sortedEvents = new ArrayList<>(events);
        sortedEvents.sort((a, b) -> Long.compare(a.epochMs(), b.epochMs()));
        this.sortedEvents = sortedEvents;
        this.anchors = prepareAnchors(sortedEvents);
    }

    /** The settings snapshot this engine replays with. */
    public UserSettingsDTO settings() {
        return settings;
    }

    /** Number of usable anchors found in the window. */
    public int anchorCount() {
        return anchors.size();
    }

    /**
     * Run the model at every prepared anchor with the given scales and collect all
     * (predicted, actual) samples.
     */
    public List<AnchorSample> replay(TwinScales scales) {
        return replay(scales, ActivityGains.NEUTRAL);
    }

    @Override
    public List<AnchorSample> replay(TwinScales scales, ActivityGains gains) {
        return replay(scales, gains, null, null);
    }

    @Override
    public List<AnchorSample> replay(TwinScales scales, ActivityGains gains,
                                     String insulinCode, CurveScale curve) {
        TwinScales s = scales.clamped();
        List<AnchorSample> out = new ArrayList<>();
        for (AnchorContext a : anchors) {
            out.addAll(samplesAt(a, s, gains, insulinCode, curve));
        }
        return out;
    }

    /**
     * Run the model at one exact instant, which need not sit on the stride grid, and collect its
     * (predicted, actual) samples. The anchor is assembled exactly as {@link #replay} assembles one
     * (same events window, CGM trend and sampling), so the two cannot drift apart. Empty when no
     * CGM reading lies within the alignment tolerance of {@code anchorEpochMs}.
     */
    public List<AnchorSample> replayAt(long anchorEpochMs, TwinScales scales) {
        return replayAt(anchorEpochMs, scales, cfg.foodFactors);
    }

    /** As {@link #replayAt(long, TwinScales)}, with these per-food factors instead of the config's. */
    public List<AnchorSample> replayAt(long anchorEpochMs, TwinScales scales,
                                       Map<String, FoodFactor> foodFactors) {
        AnchorContext a = prepareAnchorAt(anchorEpochMs, sortedEvents, foodFactors);
        if (a == null) return List.of();
        return samplesAt(a, scales.clamped(), ActivityGains.NEUTRAL, null, null);
    }

    private List<AnchorSample> samplesAt(AnchorContext a, TwinScales s, ActivityGains gains,
                                         String insulinCode, CurveScale curve) {
        List<AnchorSample> out = new ArrayList<>();
        HovorkaParameters p = applyScales(a.params(), s);
        List<InsulinDose> doses = curve == null ? a.insulin() : reshaped(a, insulinCode, curve.clamped());
        List<PredictionPointDTO> path = predictor.buildPredictionPath(
                p, rapidIob, settings, a.g0(), a.now(), a.carbs(), doses, a.longActing(),
                userId, cfg.horizonMin, activityProvider, cfg.basalDurationHours, gains,
                s.isfScale(), a.trend());
        long t0 = toEpochMs(a.now(), userZone);
        for (PredictionPointDTO pt : path) {
            int h = (int) Duration.between(a.now(), pt.getTimestamp()).toMinutes();
            if (!isSampleHorizon(h)) continue;
            Double actual = nearest(cgmT, cgmG, t0 + h * 60_000L, cfg.alignToleranceMs);
            if (actual == null) continue;
            // Unrounded: the fit differentiates this numerically with a 1e-3 step, and a value
            // rounded to 0.1 mmol/L does not move under a step that small.
            double predicted = pt.getRawPredictedGlucose() != null
                    ? pt.getRawPredictedGlucose() : pt.getPredictedGlucose();
            out.add(new AnchorSample(h, predicted, actual, a.g0(),
                    a.regime(), pt.getTimestamp().getHour(), a.window(), a.eventMs()));
        }
        return out;
    }

    // -- Anchor preparation ------------------------------------------------------

    private List<AnchorContext> prepareAnchors(List<Event> events) {
        List<AnchorContext> result = new ArrayList<>();
        if (cgmT.length == 0) return result;

        long first = cgmT[0];
        long last  = cgmT[cgmT.length - 1];
        long strideMs = cfg.strideMin * 60_000L;
        long horizonMs = cfg.horizonMin * 60_000L;

        // Collect candidate anchor times first so we can evenly subsample to the cap.
        List<Long> candidates = new ArrayList<>();
        for (long t0 = first; t0 + horizonMs <= last; t0 += strideMs) candidates.add(t0);
        int step = Math.max(1, (int) Math.ceil(candidates.size() / (double) cfg.maxAnchors));

        for (int idx = 0; idx < candidates.size(); idx += step) {
            AnchorContext anchor = prepareAnchorAt(candidates.get(idx), events, cfg.foodFactors);
            if (anchor != null) result.add(anchor);
        }
        return result;
    }

    /** The scale-independent inputs of one anchor, or null when no CGM reading is near {@code t0}. */
    private AnchorContext prepareAnchorAt(long t0, List<Event> events,
                                          Map<String, FoodFactor> factors) {
        long horizonMs = cfg.horizonMin * 60_000L;
        Double g0 = nearest(cgmT, cgmG, t0, cfg.alignToleranceMs);
        if (g0 == null) return null;
        LocalDateTime now = toLdt(t0, userZone);

        List<CarbsEntry> carbs = new ArrayList<>();
        List<InsulinDose> insulin = new ArrayList<>();
        List<String> insulinCodes = new ArrayList<>();
        List<Note> longActing = new ArrayList<>();
        boolean carbActive = false, insulinActive = false, onlyTrustedCorrections = true;

        for (Event n : events) {
            long age = t0 - n.epochMs();
            boolean inPast   = age >= 0 && age <= 8 * 3600_000L;
            boolean inFuture = age < 0 && -age <= horizonMs;
            if (n.longActing()) {
                if (age >= 0 && age <= BASAL_LOOKBACK_MS) longActing.add(makeLongActing(n, userZone));
                continue;
            }
            if (!inPast && !inFuture) continue;

            // Same entries the dashboard builds: a meal carries its GI, fiber, protein and fat
            // into the gut model, and a carb-free note with macros (a salad or eggs eaten first)
            // still counts, because its fiber and protein/fat act on the carbs that follow.
            boolean hasMacros = n.protein() > 0 || n.fat() > 0 || n.fiber() > 0;
            if (n.carbs() > 0 || (hasMacros && !n.rescue())) {
                CarbsEntry entry = CarbsEntry.builder()
                        .timestamp(toLdt(n.epochMs(), userZone)).carbs(n.carbs()).build();
                if (n.rescue()) {
                    // The marker is what makes the gut model use the rescue tMaxG rather than
                    // the user's own; a rescue has one fixed profile and no macros.
                    RescueCarbProfile.mark(entry);
                } else {
                    if (n.gi() > 0) entry.setEstimatedGi(n.gi());
                    entry.setFiber(n.fiber());
                    entry.setProtein(n.protein());
                    entry.setFat(n.fat());
                    entry.setFoodShares(n.foodShares());
                    FoodFactor f = FoodFactorBlend.blend(n.foodShares(), factors::get);
                    if (f != FoodFactor.NEUTRAL) {
                        entry.setFoodSpeedScale(f.speed());
                        entry.setFoodStrengthScale(f.strength());
                    }
                }
                carbs.add(entry);
            }
            if (n.insulin() > 0) {
                RapidInsulinIobParameters curve = cfg.curveByCode != null
                        ? cfg.curveByCode.apply(n.insulinCode()) : null;
                insulin.add(InsulinDose.builder().timestamp(toLdt(n.epochMs(), userZone))
                        .units(n.insulin()).type(InsulinDose.InsulinType.BOLUS)
                        .diaHours(curve != null ? curve.diaHours() : null)
                        .peakMinutes(curve != null ? curve.peakMinutes() : null)
                        .build());
                insulinCodes.add(n.insulinCode());
            }

            boolean active = age <= 3 * 3600_000L && -age <= horizonMs;
            if (active) {
                if (n.carbs() > 0 || n.protein() > 0 || n.fat() > 0) carbActive = true;
                if (n.insulin() > 0) {
                    insulinActive = true;
                    if (!isTrustedCorrection(n)) onlyTrustedCorrections = false;
                }
            }
        }

        if (cfg.fpuEquiv) {
            carbs = ProteinGluconeogenesis.withDelayedProteinGlucose(carbs);
        }

        Regime regime = carbActive ? Regime.MEAL
                : !insulinActive ? Regime.FASTING
                : onlyTrustedCorrections ? Regime.CORRECTION : Regime.INSULIN_ONLY;

        // CGM trend at the anchor, as the dashboard receives it from the client: the slope
        // over the preceding reading window. 0 when there is no earlier reading to take it from.
        Double before = nearest(cgmT, cgmG, t0 - TREND_WINDOW_MIN * 60_000L, cfg.alignToleranceMs);
        double trend = before == null ? 0.0 : (g0 - before) / TREND_WINDOW_MIN;
        Long eventMs = reliableEvent(t0, regime, events);
        MealWindow window = eventMs == null ? null
                : MealWindow.fromTimestamp(toLdt(eventMs, userZone)).orElse(null);
        return new AnchorContext(g0, now, carbs, insulin, insulinCodes, longActing, regime,
                baseParams, trend, window, eventMs);
    }

    // -- Reliable events ---------------------------------------------------------

    /**
     * Time of the dose a per-window scale may be fitted from at this anchor: the trusted correction,
     * or the bolus of the meal, latest up to {@code t0} and else first after it. Null in any other
     * regime, and when activity, a hypo treatment or a sensor gap disturbs the anchor's data.
     */
    private Long reliableEvent(long t0, Regime regime, List<Event> events) {
        if (regime != Regime.CORRECTION && regime != Regime.MEAL) return null;
        long end = t0 + cfg.horizonMin * 60_000L;
        Event driver = null;
        for (Event n : events) {
            if (n.activityMin() != null && n.epochMs() <= end
                    && n.epochMs() + n.activityMin() * 60_000L >= t0 - ACTIVITY_LOOKBACK_MS) return null;
            boolean near = n.epochMs() >= t0 - ACTIVE_MS && n.epochMs() <= end;
            if (!near || n.longActing()) continue;
            if (n.rescue()) return null;
            boolean drives = regime == Regime.MEAL ? n.carbs() > 0 : n.insulin() > 0;
            if (drives && (driver == null || n.epochMs() <= t0)) driver = n;
        }
        if (driver == null) return null;
        Long dose = driver.insulin() > 0 ? Long.valueOf(driver.epochMs()) : separateBolus(driver, events);
        if (dose == null || hasCgmGap(Math.min(t0, dose), end)) return null;
        return dose;
    }

    /** The first carb-free rapid bolus logged around a meal that carries no insulin itself. */
    private static Long separateBolus(Event meal, List<Event> events) {
        for (Event n : events) {
            if (!n.longActing() && n.insulin() > 0 && n.carbs() == 0
                    && Math.abs(n.epochMs() - meal.epochMs()) <= MEAL_BOLUS_TOLERANCE_MS) {
                return n.epochMs();
            }
        }
        return null;
    }

    /** Whether the sensor was silent for more than {@link #MAX_CGM_GAP_MS} within {@code [from, to]}. */
    private boolean hasCgmGap(long from, long to) {
        long last = from;
        for (long t : cgmT) {
            if (t < from) continue;
            if (t > to) break;
            if (t - last > MAX_CGM_GAP_MS) return true;
            last = t;
        }
        return to - last > MAX_CGM_GAP_MS;
    }

    // -- Parameter helpers -------------------------------------------------------

    /**
     * Apply the A_G, EGP₀ and absorption-speed scales to a parameter set. The speed is always applied
     * (the calibrator moves it off 1.0 only when asked); replay serves calibration only. The ISF scale
     * is not applied here: it is passed to the predictor, which applies it per dose - a scale put on
     * {@code p.isf()} would be ignored for every user whose settings carry an ISF.
     */
    private static HovorkaParameters applyScales(HovorkaParameters p, TwinScales s) {
        TwinScales c = s.clamped();
        return new HovorkaParameters(
                p.vG(), p.f01(),
                p.egpNet() * c.egpScale(),
                p.egp0()   * c.egpScale(),
                p.k12(), p.k21(),
                p.tMaxG(), p.aG() * c.agScale(), p.isf(), p.weightKg(),
                c.tMaxGScale());
    }

    /**
     * A bolus that can identify insulin sensitivity: logged as a correction, and taken at a reading
     * of at least {@link #MIN_CORRECTION_GLUCOSE_MMOL}. With no reading at dose time it is not trusted.
     */
    private boolean isTrustedCorrection(Event n) {
        if (!n.correction()) return false;
        Double atDose = nearest(cgmT, cgmG, n.epochMs(), cfg.alignToleranceMs);
        return atDose != null && atDose >= MIN_CORRECTION_GLUCOSE_MMOL;
    }

    /**
     * The anchor's doses with the curve of every dose of {@code insulinCode} reshaped. A dose that
     * records no insulin counts as the insulin being fitted, as it does everywhere else.
     */
    private List<InsulinDose> reshaped(AnchorContext a, String insulinCode, CurveScale curve) {
        List<InsulinDose> out = new ArrayList<>(a.insulin().size());
        for (int i = 0; i < a.insulin().size(); i++) {
            InsulinDose d = a.insulin().get(i);
            String code = a.insulinCodes().get(i);
            if (code != null && !code.equalsIgnoreCase(insulinCode)) {
                out.add(d);
                continue;
            }
            double baseDia  = d.hasOwnCurve() ? d.getDiaHours()    : rapidIob.diaHours();
            double basePeak = d.hasOwnCurve() ? d.getPeakMinutes() : rapidIob.peakMinutes();
            out.add(InsulinDose.builder().timestamp(d.getTimestamp()).units(d.getUnits()).type(d.getType())
                    .diaHours(curve.diaHours(baseDia))
                    .peakMinutes(curve.peakMinutes(basePeak, baseDia))
                    .build());
        }
        return out;
    }

    private boolean isSampleHorizon(int h) {
        for (int sh : cfg.sampleHorizons) if (sh == h) return true;
        return false;
    }

    private static Note makeLongActing(Event n, java.time.ZoneId userZone) {
        Note note = new Note();
        note.setTimestamp(toLdt(n.epochMs(), userZone));
        note.setInsulin(n.insulin() > 0 ? n.insulin() : 10.0);
        note.setType(Note.TYPE_LONG_ACTING);
        return note;
    }

    /** Instant -> the wall-clock time the user saw on their own device. */
    public static LocalDateTime toLdt(long epochMs, java.time.ZoneId userZone) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), userZone);
    }

    /**
     * The user's wall-clock time -> the instant it actually happened.
     *
     * <p>{@code notes.timestamp} holds local wall time (the client sends naive local time and the
     * column round-trips it unchanged), while {@code cgm_readings.date_timestamp} holds a true UTC
     * epoch. Converting a note's wall time with {@code ZoneOffset.UTC} - which the calibrator did -
     * placed every meal and bolus {@code userOffset} away from the glucose response it caused.</p>
     */
    public static long toEpochMs(LocalDateTime localWallTime, java.time.ZoneId userZone) {
        // atZone (not toInstant(offset)) so the offset is resolved for THIS instant: a 30-day
        // calibration window spans a DST transition twice a year, and a fixed offset would convert
        // one side of it an hour wrong. Gaps/overlaps resolve by the java.time rules.
        return localWallTime.atZone(userZone).toInstant().toEpochMilli();
    }

    /** Nearest CGM value to {@code target} within tolerance, or null. Binary search on sorted times. */
    static Double nearest(long[] t, double[] g, long target, long tolMs) {
        if (t.length == 0) return null;
        int lo = 0, hi = t.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (t[mid] < target) lo = mid + 1; else hi = mid;
        }
        int best = lo;
        if (lo > 0 && Math.abs(t[lo - 1] - target) < Math.abs(t[best] - target)) best = lo - 1;
        return Math.abs(t[best] - target) <= tolMs ? g[best] : null;
    }
}
