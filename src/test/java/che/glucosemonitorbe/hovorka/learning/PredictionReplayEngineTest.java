package che.glucosemonitorbe.hovorka.learning;

import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.service.DigitalTwinCalibrationService;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.hovorka.ActivityProvider;
import che.glucosemonitorbe.hovorka.ProteinGluconeogenesis;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.hovorka.DallaManGutModel;
import che.glucosemonitorbe.hovorka.ActivityGains;
import che.glucosemonitorbe.hovorka.HovorkaGlucosePredictionService;
import che.glucosemonitorbe.hovorka.HovorkaOdeSolver;
import che.glucosemonitorbe.hovorka.HovorkaParameters;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Plumbing test: the replay engine drives the real Hovorka ODE over a synthetic CGM trace and
 * produces finite, in-range comparison samples. Validates the engine ↔ predictor wiring end-to-end
 * (not numerical accuracy - that is the calibrator's concern).
 */
class PredictionReplayEngineTest {

    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-0000000000ab");
    private static final long T0 = 1_700_000_000_000L; // fixed epoch

    @Test
    void producesFiniteInRangeSamplesFromASyntheticTrace() {
        HovorkaGlucosePredictionService predictor = rawPredictor();
        HovorkaParameters params = params70kg();
        RapidInsulinIobParameters rapidIob = new RapidInsulinIobParameters(4.5, 55.0);

        // 8 h of CGM every 5 min, gently oscillating around 7 mmol/L.
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= 480; m += 5) {
            double mmol = 7.0 + 0.8 * Math.sin(m / 60.0);
            cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, mmol));
        }
        // One 40 g meal + 5 U bolus at t0+60 min.
        List<PredictionReplayEngine.Event> events = List.of(
                new PredictionReplayEngine.Event(T0 + 60 * 60_000L, 40.0, 5.0, false, 10.0, 8.0, 3.0));

        PredictionReplayEngine engine = new PredictionReplayEngine(
                predictor, params, rapidIob, /*settings*/ null, USER, cgm, events,
                new PredictionReplayEngine.Config());

        assertThat(engine.anchorCount()).isGreaterThan(0);

        List<AnchorSample> samples = engine.replay(TwinScales.neutral());
        assertThat(samples).isNotEmpty();
        for (AnchorSample s : samples) {
            assertThat(s.predicted()).isFinite();
            assertThat(s.predicted()).isBetween(1.0, 25.0);
            assertThat(s.actual()).isFinite();
            assertThat(s.hourOfDay()).isBetween(0, 23);
        }
    }

    @Test
    void replayAtMatchesWhatReplayEmitsForThatAnchor() {
        PredictionReplayEngine engine = engineOverEightHourTrace();

        long secondAnchor = T0 + 30 * 60_000L; // anchors sit at T0, T0+30, T0+60, ...
        List<AnchorSample> all = engine.replay(TwinScales.neutral());
        List<AnchorSample> atAnchor = engine.replayAt(secondAnchor, TwinScales.neutral());

        assertThat(atAnchor).hasSize(4);
        assertThat(atAnchor).isEqualTo(all.subList(4, 8)); // four horizons per anchor, anchor index 1
    }

    @Test
    void replayAtWithNoReadingNearTheAnchorIsEmpty() {
        PredictionReplayEngine engine = engineOverEightHourTrace();

        long threeHoursAfterTheLastReading = T0 + (480 + 180) * 60_000L;

        assertThat(engine.replayAt(threeHoursAfterTheLastReading, TwinScales.neutral())).isEmpty();
    }

    private static PredictionReplayEngine engineOverEightHourTrace() {
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= 480; m += 5) {
            cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, 7.0 + 0.8 * Math.sin(m / 60.0)));
        }
        List<PredictionReplayEngine.Event> events = List.of(
                new PredictionReplayEngine.Event(T0 + 60 * 60_000L, 40.0, 5.0, false, 10.0, 8.0, 3.0));
        return new PredictionReplayEngine(rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0),
                /*settings*/ null, USER, cgm, events, new PredictionReplayEngine.Config());
    }

    // ---
    // Regime: only a bolus logged as a correction at a high reading may identify insulin
    // sensitivity. Insulin without carbs is otherwise as likely a meal whose carbs went unlogged.
    // ---

    @Test
    void aLabelledCorrectionAtAHighReadingIsACorrectionRegime() {
        assertThat(regimesAround(11.0, bolus().asCorrection()))
                .contains(Regime.CORRECTION).doesNotContain(Regime.INSULIN_ONLY, Regime.MEAL);
    }

    @Test
    void aLabelledCorrectionNearTargetIsNotTrusted() {
        assertThat(regimesAround(6.5, bolus().asCorrection()))
                .contains(Regime.INSULIN_ONLY).doesNotContain(Regime.CORRECTION);
    }

    @Test
    void anUnlabelledCarbFreeBolusIsNotTrusted() {
        assertThat(regimesAround(11.0, bolus()))
                .contains(Regime.INSULIN_ONLY).doesNotContain(Regime.CORRECTION);
    }

    @Test
    void oneUntrustedBolusNearbySpoilsTheCorrection() {
        PredictionReplayEngine.Event preBolus =
                new PredictionReplayEngine.Event(T0 + 240 * 60_000L, 0.0, 2.0, false, 0, 0, 0);
        assertThat(regimesAround(11.0, bolus().asCorrection(), preBolus))
                .doesNotContain(Regime.CORRECTION);
    }

    @Test
    void carbsNearACorrectionMakeItAMeal() {
        PredictionReplayEngine.Event meal =
                new PredictionReplayEngine.Event(T0 + 240 * 60_000L, 30.0, 0.0, false, 0, 0, 0);
        assertThat(regimesAround(11.0, bolus().asCorrection(), meal))
                .contains(Regime.MEAL).doesNotContain(Regime.CORRECTION);
    }

    // ---
    // Per-dose insulin: a dose replays on the curve of the insulin it was, and the curve stage
    // reshapes only the doses of the insulin being fitted.
    // ---

    @Test
    void aDoseReplaysOnTheCurveOfItsOwnInsulin() {
        List<AnchorSample> onCurrent = replayFlat(null, bolus());
        List<AnchorSample> onApidra  = replayFlat(code -> "APIDRA".equals(code)
                ? new RapidInsulinIobParameters(4.5, 75.0) : new RapidInsulinIobParameters(4.0, 55.0),
                bolus().withInsulinCode("APIDRA"));

        assertThat(maxAbsDiff(onCurrent, onApidra))
                .as("a slower insulin must move the replayed curve").isGreaterThan(0.05);
    }

    @Test
    void theCurveOverrideReshapesOnlyTheFittedInsulin() {
        PredictionReplayEngine.Event fiasp = bolus().withInsulinCode("FIASP");
        PredictionReplayEngine engine = flatEngine(null, fiasp);
        CurveScale slower = new CurveScale(1.5, 1.4);

        List<AnchorSample> base    = engine.replay(TwinScales.neutral());
        List<AnchorSample> fitted  = engine.replay(TwinScales.neutral(), ActivityGains.NEUTRAL, "FIASP", slower);
        List<AnchorSample> another = engine.replay(TwinScales.neutral(), ActivityGains.NEUTRAL, "APIDRA", slower);

        assertThat(maxAbsDiff(base, fitted)).isGreaterThan(0.05);
        assertThat(maxAbsDiff(base, another)).as("a FIASP dose is not an APIDRA dose").isZero();
    }

    private static List<AnchorSample> replayFlat(
            java.util.function.Function<String, RapidInsulinIobParameters> curveByCode,
            PredictionReplayEngine.Event... events) {
        return flatEngine(curveByCode, events).replay(TwinScales.neutral());
    }

    private static PredictionReplayEngine flatEngine(
            java.util.function.Function<String, RapidInsulinIobParameters> curveByCode,
            PredictionReplayEngine.Event... events) {
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= 480; m += 5) cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, 11.0));
        PredictionReplayEngine.Config cfg = labelling();
        cfg.curveByCode = curveByCode;
        return new PredictionReplayEngine(rawPredictor(), params70kg(),
                new RapidInsulinIobParameters(4.0, 55.0), null, USER, cgm, List.of(events), cfg);
    }

    private static double maxAbsDiff(List<AnchorSample> a, List<AnchorSample> b) {
        assertThat(a).hasSameSizeAs(b).isNotEmpty();
        double max = 0.0;
        for (int i = 0; i < a.size(); i++) max = Math.max(max, Math.abs(a.get(i).predicted() - b.get(i).predicted()));
        return max;
    }

    /** 3 U, no carbs, four hours into the trace. */
    private static PredictionReplayEngine.Event bolus() {
        return new PredictionReplayEngine.Event(T0 + 240 * 60_000L, 0.0, 3.0, false, 0, 0, 0);
    }

    /** Regimes of every sample replayed over 8 h of flat CGM at {@code level}. */
    private static java.util.Set<Regime> regimesAround(double level, PredictionReplayEngine.Event... events) {
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= 480; m += 5) cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, level));
        PredictionReplayEngine engine = new PredictionReplayEngine(
                rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0), null, USER,
                cgm, List.of(events), new PredictionReplayEngine.Config());
        java.util.Set<Regime> regimes = java.util.EnumSet.noneOf(Regime.class);
        for (AnchorSample sample : engine.replay(TwinScales.neutral())) regimes.add(sample.regime());
        return regimes;
    }

    // ---
    // Timezone alignment: the calibrator replays the SAME predictor the live dashboard calls, and
    // the live path is fed the client's local wall time. Anchors must therefore be built on the
    // user's local clock, or the residual grid learns a UTC hour-of-day and the dashboard applies
    // it at a local hour-of-day - a phase shift equal to the user's UTC offset.
    // ---

    @Test
    void hourOfDayFollowsTheUsersLocalClockNotUtc() {
        List<PredictionReplayEngine.Reading> cgm = syntheticTrace();
        List<PredictionReplayEngine.Event> events = List.of(
                new PredictionReplayEngine.Event(T0 + 60 * 60_000L, 40.0, 5.0, false, 10.0, 8.0, 3.0));

        List<AnchorSample> utc = new PredictionReplayEngine(
                rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0), null,
                USER, cgm, events, new PredictionReplayEngine.Config(), ZoneOffset.UTC)
                .replay(TwinScales.neutral());

        List<AnchorSample> plus4 = new PredictionReplayEngine(
                rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0), null,
                USER, cgm, events, new PredictionReplayEngine.Config(), ZoneOffset.ofHours(4))
                .replay(TwinScales.neutral());

        assertThat(utc).isNotEmpty();
        assertThat(plus4).hasSameSizeAs(utc);
        for (int i = 0; i < utc.size(); i++) {
            int expected = (utc.get(i).hourOfDay() + 4) % 24;
            assertThat(plus4.get(i).hourOfDay())
                    .as("sample %d: a UTC+4 user's grid bucket must sit 4 hours from the UTC one", i)
                    .isEqualTo(expected);
        }
    }

    @Test
    void noteWallTimeConvertsToTheInstantItActuallyHappened() {
        // A note stored as local wall time 12:00 for a UTC+4 user happened at 08:00 UTC.
        // Treating that wall time as UTC - which the calibrator did - places the meal four hours
        // after the glucose response it caused, so the fit sees a rise with no carbs and carbs
        // with no rise.
        LocalDateTime storedWallTime = LocalDateTime.of(2026, 8, 20, 12, 0);

        long epoch = PredictionReplayEngine.toEpochMs(storedWallTime, ZoneOffset.ofHours(4));

        assertThat(epoch).isEqualTo(
                LocalDateTime.of(2026, 8, 20, 8, 0).toInstant(ZoneOffset.UTC).toEpochMilli());
        // and the round trip returns the wall time the user actually saw
        assertThat(PredictionReplayEngine.toLdt(epoch, ZoneOffset.ofHours(4)))
                .isEqualTo(storedWallTime);
    }

    // ---
    // Rescue-carb marker. `Event` is the ONLY thing the replay engine ever sees - it never gets
    // the Note - so if the rescue flag does not travel on it, the nightly twin fit models a 15 g
    // dextrose tablet on the user's 240-minute mixed-meal curve, meets a sharp real rise it cannot
    // explain, and absorbs the mismatch into agScale/isfScale, which then bias every prediction
    // for that user. The spec's promise that a rescue "cannot corrupt the parameter-titration
    // loops" is exactly this path.
    // ---

    @Test
    void aRescueEventAbsorbsFasterThanTheSameCarbsLoggedAsAMeal() {
        // A short window with a single anchor at t0, and the carbs landing 15 min into its horizon
        // so the 30-minute sample lands while both curves are still delivering.
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= 120; m += 5) {
            cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, 4.0));
        }
        long ingestedAt = T0 + 15 * 60_000L;

        List<AnchorSample> asMeal = replayWith(cgm,
                new PredictionReplayEngine.Event(ingestedAt, 15.0, 0.0, false, 0, 0, 0, false));
        List<AnchorSample> asRescue = replayWith(cgm,
                new PredictionReplayEngine.Event(ingestedAt, 15.0, 0.0, false, 0, 0, 0, true));

        assertThat(asMeal).isNotEmpty();
        assertThat(asRescue).hasSameSizeAs(asMeal);

        double mealAt30   = predictedAt(asMeal, 30);
        double rescueAt30 = predictedAt(asRescue, 30);
        assertThat(rescueAt30)
                .as("15 g on the rescue curve (tMaxG ~8.9 min) must have delivered more glucose "
                    + "15 min after ingestion than the same 15 g on the user's own curve "
                    + "(tMaxG ~26.8 min). Equal values mean Event.rescue() never reached the gut "
                    + "model and the twin is fitting a rescue as a mixed meal.")
                .isGreaterThan(mealAt30);
    }

    /** The flag must discriminate, not merely perturb: two unflagged replays are bit-identical. */
    @Test
    void twoUnflaggedReplaysAreIdenticalSoTheRescueDifferenceIsTheFlag() {
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= 120; m += 5) {
            cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, 4.0));
        }
        long ingestedAt = T0 + 15 * 60_000L;

        List<AnchorSample> a = replayWith(cgm,
                new PredictionReplayEngine.Event(ingestedAt, 15.0, 0.0, false, 0, 0, 0, false));
        // The 7-arg convenience constructor must mean "not a rescue", not "unspecified".
        List<AnchorSample> b = replayWith(cgm,
                new PredictionReplayEngine.Event(ingestedAt, 15.0, 0.0, false, 0, 0, 0));

        assertThat(a).hasSameSizeAs(b);
        for (int i = 0; i < a.size(); i++) {
            assertThat(b.get(i).predicted()).isEqualTo(a.get(i).predicted());
        }
    }

    // ---
    // Calibration must fit the model it will be applied to. Three ways it once did not: the ISF
    // scale never reached a replayed dose, the fit differentiated predictions already rounded for
    // display, and the replay built its meals differently from the dashboard.
    // ---

    @Test
    void anIsfScaleMovesAReplayedBolusWhenTheSettingsCarryAnIsf() {
        // settings.isf is what a dose's ISF resolves to for almost every user. A scale applied only
        // to the parameter fallback is invisible here, and the fit then cannot learn sensitivity.
        UserSettingsDTO settings = new UserSettingsDTO();
        settings.setAllWindowIsf(2.0);
        List<PredictionReplayEngine.Reading> cgm = flatTrace(8.0, 240);
        List<PredictionReplayEngine.Event> bolus = List.of(
                new PredictionReplayEngine.Event(T0, 0.0, 3.0, false, 0, 0, 0));
        PredictionReplayEngine engine = new PredictionReplayEngine(
                rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0), settings,
                USER, cgm, bolus, new PredictionReplayEngine.Config(), ZoneOffset.UTC);

        double neutral = predictedAt(engine.replay(TwinScales.of(1.0, 1.0)), 120);
        double scaled  = predictedAt(engine.replay(TwinScales.of(1.5, 1.0)), 120);

        assertThat(scaled)
                .as("a 1.5x ISF scale must deepen the fall from 3 U; equal values mean the scale "
                    + "never reached the dose")
                .isLessThan(neutral - 0.5);
    }

    @Test
    void replayedPredictionsKeepTheirPrecisionForTheFiniteDifferenceStep() {
        List<PredictionReplayEngine.Reading> cgm = flatTrace(6.0, 240);
        List<PredictionReplayEngine.Event> meal = List.of(
                new PredictionReplayEngine.Event(T0 + 15 * 60_000L, 40.0, 0.0, false, 0, 0, 0));
        PredictionReplayEngine engine = new PredictionReplayEngine(
                rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0), null,
                USER, cgm, meal, new PredictionReplayEngine.Config(), ZoneOffset.UTC);

        // 1e-3 is the optimiser's own relative step on a scale of 1.0.
        double base    = predictedAt(engine.replay(TwinScales.of(1.0, 1.0)), 120);
        double stepped = predictedAt(engine.replay(TwinScales.of(1.0, 1.001)), 120);

        assertThat(stepped - base)
                .as("a 0.1%% larger meal must raise the prediction by a small, non-zero amount; "
                    + "0 means the sample was rounded and the Jacobian is quantisation noise")
                .isGreaterThan(0.0)
                .isLessThan(0.05);
    }

    @Test
    void aMixedMealIsReplayedOnTheSameEntriesTheDashboardBuilds() {
        long mealAt = T0 + 15 * 60_000L;
        List<PredictionReplayEngine.Reading> cgm = flatTrace(6.0, 240);
        List<PredictionReplayEngine.Event> meal = List.of(new PredictionReplayEngine.Event(
                mealAt, 40.0, 0.0, false, /*protein*/ 30.0, /*fat*/ 30.0, /*fiber*/ 5.0, false, /*gi*/ 40.0));
        HovorkaGlucosePredictionService predictor = rawPredictor();
        RapidInsulinIobParameters rapidIob = new RapidInsulinIobParameters(4.5, 55.0);

        List<AnchorSample> replayed = new PredictionReplayEngine(
                predictor, params70kg(), rapidIob, null, USER, cgm, meal,
                new PredictionReplayEngine.Config(), ZoneOffset.UTC).replay(TwinScales.neutral());

        // The dashboard's own construction: the meal with its GI and macros, plus the delayed
        // protein glucose - and nothing for fat, which acts through the ileal brake.
        CarbsEntry entry = CarbsEntry.builder()
                .timestamp(PredictionReplayEngine.toLdt(mealAt, ZoneOffset.UTC)).carbs(40.0).build();
        entry.setEstimatedGi(40.0);
        entry.setProtein(30.0);
        entry.setFat(30.0);
        entry.setFiber(5.0);
        List<PredictionPointDTO> live = predictor.buildPredictionPath(
                params70kg(), rapidIob, null, 6.0, PredictionReplayEngine.toLdt(T0, ZoneOffset.UTC),
                ProteinGluconeogenesis.withDelayedProteinGlucose(List.of(entry)), List.of(), List.of(),
                USER, 120, ActivityProvider.NONE, BasalInsulinResolver.DEFAULT_DURATION_HOURS);

        for (int horizon : new int[]{30, 60, 90, 120}) {
            double expected = live.stream()
                    .filter(pt -> pt.getTimestamp().equals(
                            PredictionReplayEngine.toLdt(T0 + horizon * 60_000L, ZoneOffset.UTC)))
                    .findFirst().orElseThrow().getRawPredictedGlucose();
            assertThat(predictedAt(replayed, horizon))
                    .as("horizon %d min", horizon)
                    .isEqualTo(expected);
        }
    }

    private static List<PredictionReplayEngine.Reading> flatTrace(double mmol, int minutes) {
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= minutes; m += 5) {
            cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, mmol));
        }
        return cgm;
    }

    private static List<AnchorSample> replayWith(
            List<PredictionReplayEngine.Reading> cgm, PredictionReplayEngine.Event event) {
        return new PredictionReplayEngine(
                rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0), null,
                USER, cgm, List.of(event), new PredictionReplayEngine.Config(), ZoneOffset.UTC)
                .replay(TwinScales.neutral());
    }

    private static double predictedAt(List<AnchorSample> samples, int horizonMin) {
        return samples.stream()
                .filter(s -> s.horizonMin() == horizonMin)
                .mapToDouble(AnchorSample::predicted)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no sample at horizon " + horizonMin));
    }

    @Test
    void wallTimeConversionFollowsDstWithinTheCalibrationWindow() {
        // LOOKBACK_DAYS = 30, so every fit twice a year spans a DST transition. A stored fixed
        // offset would convert one side of it an hour wrong; a zone id resolves the offset per
        // instant. Europe/Berlin moved CET->CEST at 02:00 on 2026-03-29.
        ZoneId berlin = ZoneId.of("Europe/Berlin");

        LocalDateTime beforeDst = LocalDateTime.of(2026, 3, 28, 12, 0);  // CET  (UTC+1)
        LocalDateTime afterDst  = LocalDateTime.of(2026, 3, 30, 12, 0);  // CEST (UTC+2)

        assertThat(PredictionReplayEngine.toEpochMs(beforeDst, berlin)).isEqualTo(
                LocalDateTime.of(2026, 3, 28, 11, 0).toInstant(ZoneOffset.UTC).toEpochMilli());
        assertThat(PredictionReplayEngine.toEpochMs(afterDst, berlin)).isEqualTo(
                LocalDateTime.of(2026, 3, 30, 10, 0).toInstant(ZoneOffset.UTC).toEpochMilli());

        // and both round-trip to the wall time the user actually saw
        assertThat(PredictionReplayEngine.toLdt(
                PredictionReplayEngine.toEpochMs(beforeDst, berlin), berlin)).isEqualTo(beforeDst);
        assertThat(PredictionReplayEngine.toLdt(
                PredictionReplayEngine.toEpochMs(afterDst, berlin), berlin)).isEqualTo(afterDst);
    }

    private static List<PredictionReplayEngine.Reading> syntheticTrace() {
        List<PredictionReplayEngine.Reading> cgm = new ArrayList<>();
        for (int m = 0; m <= 480; m += 5) {
            cgm.add(new PredictionReplayEngine.Reading(T0 + m * 60_000L, 7.0 + 0.8 * Math.sin(m / 60.0)));
        }
        return cgm;
    }

    @Test
    void replayAppliesTwinSpeedThroughTheGammaKernel() {
        HovorkaGlucosePredictionService predictor = rawPredictor();
        predictor.setGammaAbsorptionEnabled(true);
        List<PredictionReplayEngine.Reading> cgm = flatTrace(8.0, 300);
        List<PredictionReplayEngine.Event> meal = List.of(
                new PredictionReplayEngine.Event(T0 + 30 * 60_000L, 60.0, 0.0, false, 5.0, 5.0, 5.0));
        PredictionReplayEngine engine = new PredictionReplayEngine(
                predictor, params70kg(), new RapidInsulinIobParameters(4.5, 55.0), null,
                USER, cgm, meal, new PredictionReplayEngine.Config());

        double neutral = predictedAt(engine.replay(TwinScales.neutral()), 120);
        double slower  = predictedAt(engine.replay(new TwinScales(1.0, 1.0, 1.5, 1.0)), 120);

        assertThat(slower).isNotEqualTo(neutral);
    }

    // ---
    // Reliable events: an anchor names the dose a per-window scale may be fitted from.
    // ---

    private static final long DOSE_AT = T0 + 240 * 60_000L;

    @Test
    void correctionAnchorCarriesItsWindowAndDose() {
        // T0 is 22:13 UTC, so the dose is at 02:13 UTC = 12:13 for a UTC+10 user.
        ZoneId zone = ZoneOffset.ofHours(10);
        PredictionReplayEngine engine = eventEngine(flatTrace(11.0, 600), zone, bolus().asCorrection());

        List<AnchorSample> at = engine.replayAt(T0 + 300 * 60_000L, TwinScales.neutral());

        assertThat(at).isNotEmpty().allSatisfy(s -> {
            assertThat(s.regime()).isEqualTo(Regime.CORRECTION);
            assertThat(s.eventMs()).isEqualTo(DOSE_AT);
            assertThat(s.window()).isEqualTo(MealWindow.LUNCH);
        });
        assertThat(engine.replay(TwinScales.neutral()))
                .filteredOn(s -> s.regime() != Regime.CORRECTION)
                .allSatisfy(s -> {
                    assertThat(s.eventMs()).isNull();
                    assertThat(s.window()).isNull();
                });
    }

    @Test
    void mealAnchorCarriesTheBolusBelongingToTheMeal() {
        PredictionReplayEngine.Event meal =
                new PredictionReplayEngine.Event(DOSE_AT, 40.0, 0.0, false, 0, 0, 0);
        PredictionReplayEngine.Event preBolus =
                new PredictionReplayEngine.Event(DOSE_AT - 15 * 60_000L, 0.0, 4.0, false, 0, 0, 0);
        PredictionReplayEngine.Event sameNote =
                new PredictionReplayEngine.Event(DOSE_AT, 40.0, 4.0, false, 0, 0, 0);

        assertThat(eventAt(300, flatTrace(8.0, 600), sameNote)).isEqualTo(DOSE_AT);
        assertThat(eventAt(300, flatTrace(8.0, 600), preBolus, meal)).isEqualTo(DOSE_AT - 15 * 60_000L);
        assertThat(eventAt(300, flatTrace(8.0, 600), meal)).as("unbolused meal").isNull();
    }

    @Test
    void unlabelledBolusIsNoIsfEvent() {
        assertThat(eventEngine(flatTrace(11.0, 600), ZoneOffset.UTC, bolus()).replay(TwinScales.neutral()))
                .isNotEmpty()
                .allSatisfy(s -> assertThat(s.eventMs()).isNull());
    }

    @Test
    void anchorNearActivityOrHypoTreatmentHasNoEvent() {
        PredictionReplayEngine.Event correction = bolus().asCorrection();
        // 30 min of activity ending 5.5 h before the anchor at +360; 6.5 h before the one at +420.
        PredictionReplayEngine.Event activity =
                new PredictionReplayEngine.Event(T0, 0.0, 0.0, false, 0, 0, 0).asActivity(30);
        assertThat(eventAt(360, flatTrace(11.0, 600), correction, activity)).isNull();
        assertThat(eventAt(420, flatTrace(11.0, 600), correction, activity)).isEqualTo(DOSE_AT);

        PredictionReplayEngine.Event hypo =
                new PredictionReplayEngine.Event(T0 + 330 * 60_000L, 15.0, 0.0, false, 0, 0, 0, true);
        assertThat(eventAt(240, flatTrace(11.0, 600), correction, hypo)).isNull();
        assertThat(eventAt(180, flatTrace(11.0, 600), correction, hypo))
                .as("beyond the horizon, but while the dose still acts").isNull();
        assertThat(eventAt(180, flatTrace(11.0, 600), correction, carbsAt(520, 15.0, true)))
                .as("after the dose has finished").isEqualTo(DOSE_AT);
        assertThat(eventAt(180, flatTrace(11.0, 600), correction,
                new PredictionReplayEngine.Event(T0 + 500 * 60_000L, 0.0, 0.0, false, 0, 0, 0).asActivity(30)))
                .as("activity while the dose still acts").isNull();

        // Marking must not change what is replayed.
        assertThat(eventEngine(flatTrace(11.0, 600), ZoneOffset.UTC, correction, activity)
                .replay(TwinScales.neutral()))
                .extracting(AnchorSample::predicted, AnchorSample::regime)
                .containsExactlyElementsOf(eventEngine(flatTrace(11.0, 600), ZoneOffset.UTC, correction)
                        .replay(TwinScales.neutral()).stream()
                        .map(s -> org.assertj.core.groups.Tuple.tuple(s.predicted(), s.regime())).toList());
    }

    @Test
    void cgmGapOver20MinHasNoEvent() {
        List<PredictionReplayEngine.Reading> gap20 = new ArrayList<>(flatTrace(11.0, 600));
        gap20.removeIf(r -> r.epochMs() > T0 + 260 * 60_000L && r.epochMs() < T0 + 280 * 60_000L);
        List<PredictionReplayEngine.Reading> gap25 = new ArrayList<>(flatTrace(11.0, 600));
        gap25.removeIf(r -> r.epochMs() > T0 + 260 * 60_000L && r.epochMs() < T0 + 285 * 60_000L);

        assertThat(eventAt(300, gap20, bolus().asCorrection())).isEqualTo(DOSE_AT);
        assertThat(eventAt(300, gap25, bolus().asCorrection())).isNull();
    }

    @Test
    void anActivityNoteReachesTheReplayAsActivity() {
        Note note = new Note();
        note.setTimestamp(LocalDateTime.of(2026, 8, 20, 12, 0));
        note.setType(Note.TYPE_ACTIVITY);
        note.setDurationMin(45);

        PredictionReplayEngine.Event event = DigitalTwinCalibrationService.toEvent(note, ZoneOffset.UTC);

        assertThat(event.activityMin()).isEqualTo(45);
        assertThat(event.withoutNutrition().activityMin()).isEqualTo(45);
    }

    private static PredictionReplayEngine eventEngine(
            List<PredictionReplayEngine.Reading> cgm, ZoneId zone, PredictionReplayEngine.Event... events) {
        return new PredictionReplayEngine(rawPredictor(), params70kg(), new RapidInsulinIobParameters(4.5, 55.0),
                null, USER, cgm, List.of(events), labelling(), zone);
    }

    /** The event of the anchor {@code minute} minutes into the trace. */
    private static Long eventAt(int minute, List<PredictionReplayEngine.Reading> cgm,
                                PredictionReplayEngine.Event... events) {
        List<AnchorSample> at = eventEngine(cgm, ZoneOffset.UTC, events)
                .replayAt(T0 + minute * 60_000L, TwinScales.neutral());
        assertThat(at).isNotEmpty();
        return at.get(0).eventMs();
    }

    @Test
    void correctionWithCarbsOnBoardIsNoEvent() {
        // 80 g eaten 4 h before the dose: still 20 g on board for a slow absorber, outside the meal regime.
        UserSettingsDTO slow = new UserSettingsDTO();
        slow.setCarbHalfLife(120);
        slow.setMaxCOBDuration(360);
        PredictionReplayEngine.Event meal = new PredictionReplayEngine.Event(T0, 80.0, 0.0, false, 0, 0, 0);
        PredictionReplayEngine engine = new PredictionReplayEngine(rawPredictor(), params70kg(),
                new RapidInsulinIobParameters(4.5, 55.0), slow, USER, flatTrace(11.0, 600),
                List.of(meal, bolus().asCorrection()), labelling());

        assertThat(engine.replayAt(T0 + 300 * 60_000L, TwinScales.neutral())).isNotEmpty()
                .allSatisfy(s -> {
                    assertThat(s.regime()).isEqualTo(Regime.CORRECTION);
                    assertThat(s.eventMs()).isNull();
                });
        assertThat(eventAt(300, flatTrace(11.0, 600), meal, bolus().asCorrection()))
                .as("absorbed at the default half-life").isEqualTo(DOSE_AT);
    }

    @Test
    void anotherDoseWithin90MinIsNoIsfEvent() {
        assertThat(eventAt(300, flatTrace(11.0, 600), bolus().asCorrection(), correctionAt(325))).isNull();
        assertThat(eventAt(300, flatTrace(11.0, 600), bolus().asCorrection(), correctionAt(335)))
                .isEqualTo(DOSE_AT);
        assertThat(eventAt(300, flatTrace(11.0, 600), correctionAt(155), bolus().asCorrection())).isNull();
        assertThat(eventAt(300, flatTrace(11.0, 600), correctionAt(145), bolus().asCorrection()))
                .isEqualTo(DOSE_AT);
    }

    @Test
    void nextMealWithinInsulinActionIsNoRatioEvent() {
        PredictionReplayEngine.Event meal =
                new PredictionReplayEngine.Event(DOSE_AT, 40.0, 4.0, false, 0, 0, 0);
        // Insulin acts 4.5 h: up to minute 510. The anchor at 300 sees events up to minute 420.
        assertThat(eventAt(300, flatTrace(8.0, 900), meal, carbsAt(500, 10.0, false))).isNull();
        assertThat(eventAt(300, flatTrace(8.0, 900), meal, carbsAt(520, 10.0, false))).isEqualTo(DOSE_AT);
        assertThat(eventAt(300, flatTrace(8.0, 900), meal, carbsAt(500, 9.0, false))).isEqualTo(DOSE_AT);
    }

    @Test
    void noSensorReadingAtTheEndOfInsulinActionIsNoEvent() {
        assertThat(eventAt(300, flatTrace(11.0, 480), bolus().asCorrection())).isNull();
        assertThat(eventAt(300, flatTrace(8.0, 480),
                new PredictionReplayEngine.Event(DOSE_AT, 40.0, 4.0, false, 0, 0, 0))).isNull();
    }

    @Test
    void anchorInAnUnexplainedWindowHasNoEvent() {
        PredictionReplayEngine.Config cfg = labelling();
        cfg.unexplained = List.of(new PredictionReplayEngine.TimeRange(T0 + 290 * 60_000L, T0 + 310 * 60_000L));
        PredictionReplayEngine engine = new PredictionReplayEngine(rawPredictor(), params70kg(),
                new RapidInsulinIobParameters(4.5, 55.0), null, USER, flatTrace(11.0, 600),
                List.of(bolus().asCorrection()), cfg);

        assertThat(engine.replayAt(T0 + 300 * 60_000L, TwinScales.neutral()))
                .isNotEmpty().allSatisfy(s -> assertThat(s.eventMs()).isNull());
        assertThat(engine.replayAt(T0 + 150 * 60_000L, TwinScales.neutral()))
                .as("data ends before the window")
                .isNotEmpty().allSatisfy(s -> assertThat(s.eventMs()).isEqualTo(DOSE_AT));
    }

    @Test
    void twoMealsOnOneBolusAreNoRatioEventAtAnyAnchor() {
        PredictionReplayEngine.Event bolus =
                new PredictionReplayEngine.Event(DOSE_AT, 0.0, 4.0, false, 0, 0, 0);
        PredictionReplayEngine engine = eventEngine(flatTrace(8.0, 900), ZoneOffset.UTC,
                bolus, carbsAt(240, 40.0, false), carbsAt(265, 10.0, false));

        assertThat(engine.replay(TwinScales.neutral()))
                .anySatisfy(s -> assertThat(s.regime()).isEqualTo(Regime.MEAL))
                .allSatisfy(s -> assertThat(s.eventMs()).isNull());
    }

    @Test
    void onlyANoteWithTenGramsDrivesARatioEvent() {
        PredictionReplayEngine.Event bolus =
                new PredictionReplayEngine.Event(DOSE_AT, 0.0, 4.0, false, 0, 0, 0);
        assertThat(eventAt(300, flatTrace(8.0, 600), bolus, carbsAt(240, 9.0, false))).isNull();
        assertThat(eventAt(300, flatTrace(8.0, 600), bolus, carbsAt(240, 10.0, false))).isEqualTo(DOSE_AT);
        // A later snack does not take the meal's place.
        assertThat(eventAt(300, flatTrace(8.0, 600), bolus, carbsAt(240, 40.0, false), carbsAt(270, 5.0, false)))
                .isEqualTo(DOSE_AT);
    }

    @Test
    void oneDoseGivesTheSameEventAcrossAnchors() {
        PredictionReplayEngine.Event meal =
                new PredictionReplayEngine.Event(DOSE_AT, 40.0, 4.0, false, 0, 0, 0);
        for (PredictionReplayEngine.Event event : List.of(bolus().asCorrection(), meal)) {
            for (int minute = 120; minute <= 420; minute += 30) {
                assertThat(eventAt(minute, flatTrace(11.0, 600), event))
                        .as("anchor at %d min", minute).isEqualTo(DOSE_AT);
            }
        }
    }

    private static PredictionReplayEngine.Event correctionAt(int minute) {
        return new PredictionReplayEngine.Event(T0 + minute * 60_000L, 0.0, 1.0, false, 0, 0, 0).asCorrection();
    }

    private static PredictionReplayEngine.Event carbsAt(int minute, double grams, boolean rescue) {
        return new PredictionReplayEngine.Event(T0 + minute * 60_000L, grams, 0.0, false, 0, 0, 0, rescue);
    }

    private static PredictionReplayEngine foodEngine(PredictionReplayEngine.Config cfg, boolean withShares) {
        HovorkaGlucosePredictionService predictor = rawPredictor();
        predictor.setGammaAbsorptionEnabled(true);
        PredictionReplayEngine.Event meal =
                new PredictionReplayEngine.Event(T0 + 30 * 60_000L, 60.0, 0.0, false, 5.0, 5.0, 5.0);
        if (withShares) meal = meal.withFoodShares(List.of(new FoodShare("7", 60.0)));
        return new PredictionReplayEngine(predictor, params70kg(), new RapidInsulinIobParameters(4.5, 55.0),
                null, USER, flatTrace(8.0, 300), List.of(meal), cfg);
    }

    private static double maxPredicted(List<AnchorSample> samples) {
        return samples.stream().mapToDouble(AnchorSample::predicted).max().orElseThrow();
    }

    @Test
    void emptyFactorsAreBitIdentical() {
        PredictionReplayEngine plain = foodEngine(new PredictionReplayEngine.Config(), false);
        PredictionReplayEngine shared = foodEngine(new PredictionReplayEngine.Config(), true);

        assertThat(plain.replayAt(T0, TwinScales.neutral(), Map.of()))
                .isNotEmpty()
                .isEqualTo(plain.replayAt(T0, TwinScales.neutral()));
        assertThat(shared.replayAt(T0, TwinScales.neutral(), Map.of()))
                .as("shares alone change nothing")
                .isEqualTo(plain.replayAt(T0, TwinScales.neutral()));
    }

    @Test
    void withoutNutritionDropsFoodShares() {
        PredictionReplayEngine.Event shared =
                new PredictionReplayEngine.Event(T0 + 30 * 60_000L, 60.0, 0.0, false, 5.0, 5.0, 5.0)
                        .withFoodShares(List.of(new FoodShare("7", 60.0)));
        assertThat(shared.withoutNutrition().foodShares()).isEmpty();

        HovorkaGlucosePredictionService predictor = rawPredictor();
        predictor.setGammaAbsorptionEnabled(true);
        java.util.function.Function<PredictionReplayEngine.Event, PredictionReplayEngine> engineOf =
                e -> new PredictionReplayEngine(predictor, params70kg(),
                        new RapidInsulinIobParameters(4.5, 55.0), null, USER, flatTrace(8.0, 300),
                        List.of(e), new PredictionReplayEngine.Config());
        PredictionReplayEngine.Event plain = new PredictionReplayEngine.Event(
                T0 + 30 * 60_000L, 60.0, 0.0, false, 5.0, 5.0, 5.0).withoutNutrition();
        assertThat(engineOf.apply(shared.withoutNutrition()).replayAt(T0, TwinScales.neutral(),
                Map.of("7", new FoodFactor(1.0, 1.4))))
                .isNotEmpty()
                .isEqualTo(engineOf.apply(plain).replayAt(T0, TwinScales.neutral(), Map.of()));
    }

    @Test
    void strengthFactorRaisesTheReplayedRise() {
        PredictionReplayEngine engine = foodEngine(new PredictionReplayEngine.Config(), true);

        double plain = maxPredicted(engine.replayAt(T0, TwinScales.neutral(), Map.of()));
        double stronger = maxPredicted(engine.replayAt(T0, TwinScales.neutral(),
                Map.of("7", new FoodFactor(1.0, 1.4))));

        assertThat(stronger).isGreaterThan(plain);
    }

    @Test
    void configFactorsApplyToEveryAnchor() {
        PredictionReplayEngine.Config withFactors = new PredictionReplayEngine.Config();
        withFactors.foodFactors = Map.of("7", new FoodFactor(1.0, 1.4));

        PredictionReplayEngine plain = foodEngine(new PredictionReplayEngine.Config(), true);
        PredictionReplayEngine factored = foodEngine(withFactors, true);

        assertThat(factored.replay(TwinScales.neutral())).isNotEqualTo(plain.replay(TwinScales.neutral()));
        assertThat(factored.replayAt(T0, TwinScales.neutral()))
                .isNotEqualTo(plain.replayAt(T0, TwinScales.neutral()));
    }

    private static HovorkaGlucosePredictionService rawPredictor() {
        DallaManGutModel gut = new DallaManGutModel();
        HovorkaOdeSolver solver = new HovorkaOdeSolver(gut);
        BasalInsulinResolver basal = new BasalInsulinResolver();
        // The pre-fetched overload used by the engine never touches these collaborators.
        return new HovorkaGlucosePredictionService(
                mock(che.glucosemonitorbe.hovorka.HovorkaParameterService.class),
                solver, basal,
                mock(che.glucosemonitorbe.service.UserInsulinPreferencesService.class),
                gut,
                mock(che.glucosemonitorbe.service.UserSettingsService.class),
                PredictionResidualProvider.NONE);
    }

    private static HovorkaParameters params70kg() {
        double w = 70.0;
        double vG = HovorkaParameters.VG_PER_KG * w;
        double f01 = HovorkaParameters.F01_PER_KG * w;
        double egp0 = HovorkaParameters.EGP0_PER_KG * w;
        return new HovorkaParameters(vG, f01, f01, egp0,
                HovorkaParameters.K12_POP, HovorkaParameters.K21_POP,
                45.0 / 1.68, 1.0, 2.2, w);
    }

    private static PredictionReplayEngine.Config labelling() {
        PredictionReplayEngine.Config cfg = new PredictionReplayEngine.Config();
        cfg.labelReliableEvents = true;
        return cfg;
    }

    @Test
    @DisplayName("Reliable events: a dose is judged once, however many anchors it drives")
    void aDoseIsJudgedOnce() {
        long[] t = new long[120];
        double[] g = new double[120];
        for (int i = 0; i < t.length; i++) {
            t[i] = i * 300_000L;
            g[i] = 12.0;
        }
        java.util.concurrent.atomic.AtomicInteger judged = new java.util.concurrent.atomic.AtomicInteger();
        PredictionReplayEngine.Config cfg = labelling();
        cfg.curveByCode = code -> {
            judged.incrementAndGet();
            return new RapidInsulinIobParameters(4.0, 55.0);
        };
        long doseAt = 60 * 60_000L;
        List<PredictionReplayEngine.Event> events = List.of(new PredictionReplayEngine.Event(
                doseAt, 0, 2.0, false, 0, 0, 0).asCorrection());
        ReliableEvents reliable = new ReliableEvents(cfg, null, null, ZoneOffset.UTC, t, g);

        for (int m = 0; m <= 120; m += 30) {
            assertThat(reliable.eventMs(m * 60_000L, Regime.CORRECTION, events)).isEqualTo(doseAt);
        }

        assertThat(judged).hasValue(1);
    }

    @Test
    @DisplayName("Reliable events: no anchor is labelled unless asked for")
    void labellingIsOffByDefault() {
        assertThat(new PredictionReplayEngine.Config().labelReliableEvents).isFalse();
    }
}
