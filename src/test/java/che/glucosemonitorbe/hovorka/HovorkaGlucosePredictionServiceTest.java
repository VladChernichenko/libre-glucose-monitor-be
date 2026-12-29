package che.glucosemonitorbe.hovorka;

import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * TDD Red->Green tests for the EGP steady-state bug.
 *
 * <h3>Bug</h3>
 * When no long-acting insulin is logged, {@link BasalInsulinResolver#resolveEgpSuppression}
 * returns 0.0, causing {@code egpNow = EGP0 = 1.127 mmol/min} (>> f01 = 0.679 mmol/min).
 * Net +0.448 mmol/min drives glucose from 7.2 to ~16 mmol/L in 4 h - even with no COB or IOB.
 *
 * <h3>Fix</h3>
 * When {@code longActingNotes} is empty, default {@code egpNow = f01()} - the steady-state
 * assumption for a T1D patient on continuous background basal that isn't individually logged.
 */
@ExtendWith(MockitoExtension.class)
class HovorkaGlucosePredictionServiceTest {

    @Mock HovorkaParameterService paramService;
    @Mock UserInsulinPreferencesService insulinPrefsService;
    @Mock UserSettingsService userSettingsService;

    private HovorkaGlucosePredictionService service;
    private HovorkaParameters params;

    private static final UUID USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final LocalDateTime NOW = LocalDateTime.of(2024, 6, 1, 10, 0);

    @BeforeEach
    void setUp() {
        DallaManGutModel gutModel  = new DallaManGutModel();
        HovorkaOdeSolver solver    = new HovorkaOdeSolver(gutModel);
        BasalInsulinResolver basal = new BasalInsulinResolver();
        service = new HovorkaGlucosePredictionService(
                paramService, solver, basal, insulinPrefsService, gutModel, userSettingsService,
                PredictionResidualProvider.NONE);

        double weight = 70.0;
        double vG  = HovorkaParameters.VG_PER_KG * weight;
        double f01 = HovorkaParameters.F01_PER_KG * weight;
        double egp0 = HovorkaParameters.EGP0_PER_KG * weight;
        params = new HovorkaParameters(
                vG, f01, f01, egp0,
                HovorkaParameters.K12_POP, HovorkaParameters.K21_POP,
                45.0 / 1.68, 0.80, 2.2, weight);

        when(insulinPrefsService.getRapidIobParameters(any()))
                .thenReturn(new RapidInsulinIobParameters(4.5, 55.0));
    }

    // ---
    // RED before fix, GREEN after fix
    // ---

    @Test
    void noCobNoIob_noLongActing_glucoseRemainsNearBaseline() {
        // No carbs, no bolus, no long-acting notes -> glucose must stay flat.
        // Before fix: egpNow = EGP0 = 1.127 >> f01 = 0.679 -> net +0.448 mmol/min -> FAILS.
        // After fix:  egpNow = f01 (steady-state default)   -> glucose stays flat -> PASSES.
        double g0 = 7.2;

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(), List.of(), List.of(),
                USER_ID, 240);

        assertThat(curve).isNotEmpty();
        curve.forEach(pt ->
                assertThat(pt.getPredictedGlucose())
                        .as("G at %s (COB=0, IOB=0, no basal logged)", pt.getTimestamp())
                        .isBetween(5.7, 8.7));   // g0 ± 1.5 mmol/L
    }

    // ---
    // Bug candidate: does the chart jump right at "now", or rise gradually?
    // ---

    @Test
    @DisplayName("Waning basal (26h post-injection): rises over 4h but must not jump at t+5min")
    void waningBasal_noCobNoIob_risesGraduallyWithoutInitialJump() {
        double g0 = 6.1;
        Note basal = new Note();
        basal.setUserId(USER_ID);
        basal.setTimestamp(NOW.minusHours(26));
        basal.setInsulin(20.0);
        basal.setType(Note.TYPE_LONG_ACTING);
        basal.setMeal("Long-acting");

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(), List.of(), List.of(basal),
                USER_ID, 240);

        assertThat(curve).isNotEmpty();

        // Sanity: waning basal (24-32h taper) should raise glucose over the 4h window even
        // with zero COB/IOB - this is the expected/legitimate model behaviour.
        double at2h = curve.get(23).getPredictedGlucose(); // minute 120
        assertThat(at2h).as("EGP suppression fading over the 24-32h taper should raise glucose "
                + "above baseline by the 2h mark").isGreaterThan(g0);

        // Bug candidate: the chart in the screenshots shows a near-vertical jump right at
        // "now", not a gradual rise. The very first emitted point (t+5min) should differ
        // from the current sensor reading by a clinically plausible amount only, not jump.
        double firstPoint = curve.get(0).getPredictedGlucose(); // minute 5
        assertThat(firstPoint).as("First 5-min point %.2f should be close to currentGlucose %.2f - "
                + "a large gap here would show up as a visible jump at the chart's solid/dashed boundary",
                firstPoint, g0).isCloseTo(g0, within(0.15));
    }

    @Test
    @DisplayName("Active correction bolus + recent meal: first forward point must not kink relative to the following points' trend")
    void activeDoseAndMeal_firstEmittedPoint_noKinkAtWarmupBoundary() {
        double g0 = 6.4;

        InsulinDose correction = InsulinDose.builder()
                .timestamp(NOW.minusMinutes(82))
                .units(5.0)
                .build();
        CarbsEntry lunch = CarbsEntry.builder()
                .timestamp(NOW.minusMinutes(34))
                .carbs(10.0)
                .build();

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(lunch), List.of(correction), List.of(),
                USER_ID, 240);

        assertThat(curve).hasSizeGreaterThanOrEqualTo(3);

        double p0 = curve.get(0).getPredictedGlucose(); // minute 5
        double p1 = curve.get(1).getPredictedGlucose(); // minute 10
        double p2 = curve.get(2).getPredictedGlucose(); // minute 15

        double stepIntoP0 = p0 - g0;
        double stepP0toP1 = p1 - p0;
        double stepP1toP2 = p2 - p1;
        double localTrend = (stepP0toP1 + stepP1toP2) / 2.0;

        // The step from the anchor into the first emitted point should be roughly consistent
        // with the trend the curve is already following one and two steps later - not an
        // outlier kink. 0.3 mmol/L in one 5-min step is already a generous allowance (the
        // screenshot's visible jump was roughly 0.6-0.8 mmol/L in a single step).
        assertThat(stepIntoP0 - localTrend)
                .as("Step from currentGlucose (%.2f) into the first point (%.2f) is %.2f, but the "
                        + "curve's own local trend one/two steps later is %.2f - a large gap here "
                        + "is the discontinuity seen in the screenshot (correction bolus + meal "
                        + "both active), not present in the idle case", g0, p0, stepIntoP0, localTrend)
                .isCloseTo(0.0, within(0.3));
    }

    // ---
    // Regression: meal logged at exactly "now" (minsAgo=0) must not be dropped
    // ---

    @Test
    void prospectiveMealAtNow_glucoseRisesDespiteTimestampEqualsNow() {
        // Bug: GlucosePredictService adds the prospective meal with timestamp=now.
        // minsAgo=0 -> buildFutureCarbTimeline stored it at key=0.
        // Integration loop starts at min=1 -> key=0 is NEVER consumed -> flat curve.
        // Fix: clamp futureMin to max(1, abs(minsAgo)).
        double g0 = 5.8;

        CarbsEntry meal = CarbsEntry.builder()
                .timestamp(NOW)   // exactly "now" -> minsAgo=0 -> was silently dropped before fix
                .carbs(35.0)
                .build();

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(meal), List.of(), List.of(),
                USER_ID, 240);

        assertThat(curve).isNotEmpty();
        double peakG = curve.stream()
                .mapToDouble(PredictionPointDTO::getPredictedGlucose)
                .max().orElse(g0);
        // 35g carbs with no insulin must drive glucose above baseline
        assertThat(peakG).isGreaterThan(g0 + 1.0);
    }

    @Test
    void pastCarbEntry_minsAgoNegative_deliveredAtCorrectFutureMinute() {
        // A meal timestamp 30 min in the future (minsAgo=-30) must be delivered at min=30.
        double g0 = 5.5;

        CarbsEntry futureMeal = CarbsEntry.builder()
                .timestamp(NOW.plusMinutes(30))   // 30 min in future
                .carbs(40.0)
                .build();

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(futureMeal), List.of(), List.of(),
                USER_ID, 240);

        // Glucose should be flat for first ~30 min then rise
        PredictionPointDTO at25min = curve.stream()
                .filter(p -> p.getTimestamp().equals(NOW.plusMinutes(25))).findFirst().orElse(null);
        PredictionPointDTO at120min = curve.stream()
                .filter(p -> p.getTimestamp().equals(NOW.plusMinutes(120))).findFirst().orElse(null);

        if (at25min != null && at120min != null) {
            assertThat(at120min.getPredictedGlucose()).isGreaterThan(at25min.getPredictedGlucose());
        }
    }

    // ---
    // Regression: IOB timeline must not "fold" a past dose back toward full IOB
    // ---

    @Test
    @DisplayName("past insulin dose: glucose falls from the first prediction point (no flat 'fold' artifact)")
    void pastInsulinDose_glucoseFallsImmediately_noFlatFoldArtifact() {
        // Bolus given 35 min ago, no carbs, no long-acting basal logged.
        // Bug: minsAgoAtStep = minsAgoDose - m made IOB *rise* toward the full
        // dose for m in [0, 35), so iobActivityRate = max(0, IOB[m]-IOB[m+1]) was
        // 0 for the first ~35 min - a flat prediction even though insulin (already
        // near its activity peak) should be lowering glucose immediately.
        double g0 = 8.3;

        InsulinDose dose = InsulinDose.builder()
                .timestamp(NOW.minusMinutes(35))
                .units(3.0)
                .build();

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(), List.of(dose), List.of(),
                USER_ID, 60);

        assertThat(curve).isNotEmpty();
        assertThat(curve.get(0).getPredictedGlucose())
                .as("G at t=5min must already be below baseline (%.1f) - insulin given 35 min ago "
                    + "is near its activity peak and should be lowering glucose immediately, "
                    + "not held flat for ~35 min.", g0)
                .isLessThan(g0);
    }

    // ---
    // Regression: prospective insulin dose (minsAgoDose < 0) must not act early
    // ---

    @Test
    @DisplayName("One unit with exactly gramsPerUnit grams of carbs lands back at the starting glucose")
    void mealCoveredAtTheUsersRatio_landsBackAtStart() {
        double g0 = 7.0;
        double gramsPerUnit = 12.0;
        HovorkaParameters covered = withMealMagnitude(
                HovorkaParameterService.mealMagnitude(params.isf(), params.vG(), gramsPerUnit));

        CarbsEntry meal = CarbsEntry.builder().timestamp(NOW).carbs(gramsPerUnit).build();
        InsulinDose bolus = InsulinDose.builder().timestamp(NOW).units(1.0).build();

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                covered, g0, NOW, List.of(meal), List.of(bolus), List.of(), USER_ID, 480);

        assertThat(curve.get(curve.size() - 1).getPredictedGlucose())
                .as("carbs and insulin priced at the same ratio cancel once both are spent")
                .isCloseTo(g0, within(0.3));
    }

    @Test
    @DisplayName("A larger grams-per-unit ratio lowers the forecast for the same meal")
    void largerGramsPerUnit_lowersTheMealRise() {
        CarbsEntry meal = CarbsEntry.builder().timestamp(NOW).carbs(40.0).build();
        double peakAt6 = peak(service.buildPredictionPath(
                withMealMagnitude(HovorkaParameterService.mealMagnitude(params.isf(), params.vG(), 6.0)),
                6.0, NOW, List.of(meal), List.of(), List.of(), USER_ID, 240));
        double peakAt12 = peak(service.buildPredictionPath(
                withMealMagnitude(HovorkaParameterService.mealMagnitude(params.isf(), params.vG(), 12.0)),
                6.0, NOW, List.of(meal), List.of(), List.of(), USER_ID, 240));
        assertThat(peakAt12).isLessThan(peakAt6 - 1.0);
    }

    private HovorkaParameters withMealMagnitude(double aG) {
        return new HovorkaParameters(
                params.vG(), params.f01(), params.egpNet(), params.egp0(), params.k12(), params.k21(),
                params.tMaxG(), aG, params.isf(), params.weightKg());
    }

    private static double peak(List<PredictionPointDTO> curve) {
        return curve.stream().mapToDouble(PredictionPointDTO::getPredictedGlucose).max().orElseThrow();
    }

    @Test
    @DisplayName("future-timestamped insulin dose: prediction matches no-dose curve until delivery, "
                  + "then diverges lower")
    void prospectiveInsulinDose_matchesBaselineUntilDelivery_thenDivergesLower() {
        // A bolus dosed 20 min in the future (minsAgoDose = -20) must contribute zero
        // IOB/activity until its delivery minute - mirroring
        // pastCarbEntry_minsAgoNegative_deliveredAtCorrectFutureMinute for carbs.
        double g0 = 8.0;

        InsulinDose futureDose = InsulinDose.builder()
                .timestamp(NOW.plusMinutes(20))
                .units(3.0)
                .build();

        List<PredictionPointDTO> withDose = service.buildPredictionPath(
                params, g0, NOW, List.of(), List.of(futureDose), List.of(), USER_ID, 60);
        List<PredictionPointDTO> noDose = service.buildPredictionPath(
                params, g0, NOW, List.of(), List.of(), List.of(), USER_ID, 60);

        // Before delivery (t=5,15min): identical to the no-dose curve - the prospective
        // dose must contribute zero IOB/activity before its delivery minute.
        assertThat(glucoseAt(withDose, 5))
                .as("G at t=5min must match the no-dose curve - dose is not delivered for 20 more minutes")
                .isEqualTo(glucoseAt(noDose, 5));
        assertThat(glucoseAt(withDose, 15))
                .as("G at t=15min must match the no-dose curve - dose is not delivered for 5 more minutes")
                .isEqualTo(glucoseAt(noDose, 15));

        // After delivery (t=60min): the dose has been active ~40 min and must lower
        // glucose relative to the no-dose curve.
        assertThat(glucoseAt(withDose, 60))
                .as("G at t=60min must be lower than the no-dose curve - dose delivered at t=20min "
                    + "has been active ~40 min")
                .isLessThan(glucoseAt(noDose, 60));
    }

    // ---
    // Regression: IOB activity rate must align with the simulation step it's applied to
    // ---

    @Test
    @DisplayName("regression: insulin activity rate at step `min` reflects IOB decay during "
                  + "[min-1,min], not [min,min+1]")
    void iobActivityRate_alignedWithSimulationStep_notOneMinuteAhead() {
        double g0 = 8.0;
        double units = 3.0;
        long minsAgoDose = 20;
        double diaHours = 4.5;
        double peakMinutes = 55.0;

        InsulinDose dose = InsulinDose.builder()
                .timestamp(NOW.minusMinutes(minsAgoDose))
                .units(units)
                .build();

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW, List.of(), List.of(dose), List.of(), USER_ID, 60);

        // First emitted point is at min=5 (DENSE_STEP_MIN). iob[m] = IOB at "now + m minutes".
        double iob4 = InsulinCalculatorService.iobOpenApsExponential(units, minsAgoDose + 4, diaHours, peakMinutes);
        double iob5 = InsulinCalculatorService.iobOpenApsExponential(units, minsAgoDose + 5, diaHours, peakMinutes);

        // The activity applied during the step that produces the t=5min point (step min=5)
        // must be the IOB decay during [now+4,now+5] - iob[4]-iob[5] - not [now+5,now+6].
        double activityRate = Math.max(0.0, iob4 - iob5);
        double insulinEffect = params.isf() * params.effectiveInsulinVolume() * activityRate;
        double insulinEff = -insulinEffect * 5; // DENSE_STEP_MIN
        double expected = Math.round(insulinEff * 100.0) / 100.0;

        assertThat(curve.get(0).getInsulinActivityEffect())
                .as("insulinActivityEffect at t=5min must reflect IOB decay during [now+4,now+5]")
                .isEqualTo(expected);
    }

    // ---
    // Regression: manual per-meal-window ISF override (isfBreakfast/isfLunch/isfDinner)
    // must apply to the Hovorka insulin-effect term, not just the OpenAPS path.
    // ---

    @Test
    @DisplayName("regression: a dose given in a meal window with an ISF override uses "
                  + "that override, not a single static ISF resolved once at request time")
    void insulinEffect_usesPerMealWindowIsfOverride_notStaticIsf() {
        double g0 = 8.0;
        double units = 3.0;
        long minsAgoDose = 20;
        double diaHours = 4.5;
        double peakMinutes = 55.0;

        // NOW = 2024-06-01 10:00 -> dose given at 09:40, BREAKFAST (05:00-11:00).
        InsulinDose dose = InsulinDose.builder()
                .timestamp(NOW.minusMinutes(minsAgoDose))
                .units(units)
                .build();

        UserSettingsDTO settings = new UserSettingsDTO();
        settings.setAllWindowIsf(params.isf());   // 2.2, matches the Hovorka-calibrated fallback
        settings.setIsfBreakfast(0.5);   // manual override for the morning window

        when(userSettingsService.getUserSettings(USER_ID)).thenReturn(settings);

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW, List.of(), List.of(dose), List.of(), USER_ID, 60);

        double iob4 = InsulinCalculatorService.iobOpenApsExponential(units, minsAgoDose + 4, diaHours, peakMinutes);
        double iob5 = InsulinCalculatorService.iobOpenApsExponential(units, minsAgoDose + 5, diaHours, peakMinutes);
        double activityRate = Math.max(0.0, iob4 - iob5);

        // Expected using isfBreakfast(0.5), resolved from the dose's own 09:40 timestamp -
        // NOT the static Hovorka-calibrated isf (2.2).
        double expectedEffect = -(0.5 * params.effectiveInsulinVolume() * activityRate) * 5;
        double expectedRounded = Math.round(expectedEffect * 100.0) / 100.0;

        assertThat(curve.get(0).getInsulinActivityEffect())
                .as("insulinActivityEffect at t=5min must use isfBreakfast (0.5), resolved "
                    + "from the dose's 09:40 timestamp, not the static Hovorka-calibrated "
                    + "isf (%.1f)", params.isf())
                .isEqualTo(expectedRounded);
    }

    @Test
    @DisplayName("regression: a dose's ISF is resolved from its OWN administration time, "
                  + "not the wall-clock time its insulin activity is later consumed - a "
                  + "dinner-time correction bolus keeps isfDinner even once its activity "
                  + "plays out after the dinner window ends")
    void insulinEffect_resolvesIsfFromDoseTimestamp_evenWhenActivityCrossesIntoNight() {
        double g0 = 11.1;
        double units = 1.0;
        long minsAgoDose = 20;
        double diaHours = 4.5;
        double peakMinutes = 55.0;

        // "now" = 21:55 (DINNER, 16:00-21:59). First emitted point is now+5min = 22:00,
        // which is NIGHT (22:00-04:59, no ISF override) per MealWindow.
        LocalDateTime now = LocalDateTime.of(2024, 6, 1, 21, 55);

        // Dose given at 21:35 - still within DINNER.
        InsulinDose dose = InsulinDose.builder()
                .timestamp(now.minusMinutes(minsAgoDose))
                .units(units)
                .build();

        UserSettingsDTO settings = new UserSettingsDTO();
        settings.setAllWindowIsf(params.isf());   // 2.2, the NIGHT fallback (no override for NIGHT)
        settings.setIsfDinner(4.0);      // manual override for the dinner window

        when(userSettingsService.getUserSettings(USER_ID)).thenReturn(settings);

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, now, List.of(), List.of(dose), List.of(), USER_ID, 60);

        double iob4 = InsulinCalculatorService.iobOpenApsExponential(units, minsAgoDose + 4, diaHours, peakMinutes);
        double iob5 = InsulinCalculatorService.iobOpenApsExponential(units, minsAgoDose + 5, diaHours, peakMinutes);
        double activityRate = Math.max(0.0, iob4 - iob5);

        // Expected using isfDinner(4.0), resolved from the dose's 21:35 timestamp - NOT
        // the NIGHT fallback isf (2.2) that applies at the 22:00 consumption time.
        double expectedEffect = -(4.0 * params.effectiveInsulinVolume() * activityRate) * 5;
        double expectedRounded = Math.round(expectedEffect * 100.0) / 100.0;

        assertThat(curve.get(0).getInsulinActivityEffect())
                .as("insulinActivityEffect at t=22:00 (NIGHT, no override) must still use "
                    + "isfDinner (4.0) because the dose was given at 21:35 in DINNER, not "
                    + "the NIGHT fallback isf (%.1f)", params.isf())
                .isEqualTo(expectedRounded);
    }

    @Test
    @DisplayName("regression: two doses given in different meal windows each use their own "
                  + "resolved ISF, summed independently - not a single ISF for the whole path")
    void insulinEffect_multipleDoses_eachUsesOwnDoseTimeIsf_summedIndependently() {
        double g0 = 8.0;
        double unitsBreakfast = 2.0;
        double unitsLunch = 1.0;
        double diaHours = 4.5;
        double peakMinutes = 55.0;

        // "now" = 11:05 (LUNCH, 11:00-15:59).
        LocalDateTime now = LocalDateTime.of(2024, 6, 1, 11, 5);

        // Dose A given at 10:40 - BREAKFAST (05:00-10:59) -> isfBreakfast.
        long minsAgoA = 25;
        InsulinDose doseBreakfast = InsulinDose.builder()
                .timestamp(now.minusMinutes(minsAgoA))
                .units(unitsBreakfast)
                .build();

        // Dose B given at 11:00 - LUNCH (11:00-15:59) -> isfLunch.
        long minsAgoB = 5;
        InsulinDose doseLunch = InsulinDose.builder()
                .timestamp(now.minusMinutes(minsAgoB))
                .units(unitsLunch)
                .build();

        UserSettingsDTO settings = new UserSettingsDTO();
        settings.setAllWindowIsf(params.isf());   // 2.2, fallback (unused here - both doses have overrides)
        settings.setIsfBreakfast(0.5);
        settings.setIsfLunch(1.5);

        when(userSettingsService.getUserSettings(USER_ID)).thenReturn(settings);

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, now, List.of(), List.of(doseBreakfast, doseLunch), List.of(), USER_ID, 60);

        double iobA4 = InsulinCalculatorService.iobOpenApsExponential(unitsBreakfast, minsAgoA + 4, diaHours, peakMinutes);
        double iobA5 = InsulinCalculatorService.iobOpenApsExponential(unitsBreakfast, minsAgoA + 5, diaHours, peakMinutes);
        double activityRateA = Math.max(0.0, iobA4 - iobA5);

        double iobB4 = InsulinCalculatorService.iobOpenApsExponential(unitsLunch, minsAgoB + 4, diaHours, peakMinutes);
        double iobB5 = InsulinCalculatorService.iobOpenApsExponential(unitsLunch, minsAgoB + 5, diaHours, peakMinutes);
        double activityRateB = Math.max(0.0, iobB4 - iobB5);

        // Each dose's own ISF (0.5 for the 10:40 BREAKFAST dose, 1.5 for the 11:00 LUNCH
        // dose) applies to that dose's own activity - neither uses the other's ISF nor
        // the global fallback (2.2).
        double expectedEffect = -((0.5 * activityRateA + 1.5 * activityRateB) * params.effectiveInsulinVolume()) * 5;
        double expectedRounded = Math.round(expectedEffect * 100.0) / 100.0;

        assertThat(curve.get(0).getInsulinActivityEffect())
                .as("insulinActivityEffect at t=5min must sum each dose's own activity rate "
                    + "weighted by its own dose-time ISF (0.5 + 1.5), not a single shared ISF")
                .isEqualTo(expectedRounded);
    }

    // ---
    // MARK: Gap 1 - K_ABS scaling with tMaxG
    // ---

    @Test
    @DisplayName("a tMaxG three times the default -> the glucose peak appears later")
    void tripledTMaxG_glucosePeakShiftsRight() {
        double baseTMaxG = DallaManGutModel.BASE_T_MAX_G_MIN;      // ≈ 26.8 min (45-min carb half-life)
        double hfTMaxG   = baseTMaxG * 3.0;                        // ≈ 80.4 min (three times the default)

        HovorkaParameters baseP = paramsWithTMaxG(baseTMaxG);
        HovorkaParameters hfP   = paramsWithTMaxG(hfTMaxG);

        // 60 g carbs at t=0; no insulin
        CarbsEntry meal = CarbsEntry.builder().timestamp(NOW).carbs(60.0).build();

        // 500-min window: the default GI (70) scales absorption 1.0; the long window lets both
        // peaks resolve.
        List<PredictionPointDTO> curveBase = service.buildPredictionPath(
                baseP, 5.5, NOW, List.of(meal), List.of(), List.of(), USER_ID, 500);
        List<PredictionPointDTO> curveHF = service.buildPredictionPath(
                hfP,   5.5, NOW, List.of(meal), List.of(), List.of(), USER_ID, 500);

        int peakMinBase = peakMinute(curveBase);
        int peakMinHF   = peakMinute(curveHF);

        assertThat(peakMinHF)
                .as("A tripled tMaxG (%.1f min) must shift the glucose peak right of the default (%.1f min). "
                    + "Base peak at %d min, HF peak at %d min.",
                    hfTMaxG, baseTMaxG, peakMinBase, peakMinHF)
                .isGreaterThan(peakMinBase);
    }

    @Test
    @DisplayName("a tMaxG three times the default -> lower early glucose (t=60 min)")
    void tripledTMaxG_lowerEarlyGlucose() {
        double baseTMaxG = DallaManGutModel.BASE_T_MAX_G_MIN;
        double hfTMaxG   = baseTMaxG * 3.0;

        CarbsEntry meal = CarbsEntry.builder().timestamp(NOW).carbs(60.0).build();

        List<PredictionPointDTO> curveBase = service.buildPredictionPath(
                paramsWithTMaxG(baseTMaxG), 5.5, NOW,
                List.of(meal), List.of(), List.of(), USER_ID, 300);
        List<PredictionPointDTO> curveHF = service.buildPredictionPath(
                paramsWithTMaxG(hfTMaxG), 5.5, NOW,
                List.of(meal), List.of(), List.of(), USER_ID, 300);

        double gAt60_base = glucoseAt(curveBase, 60);
        double gAt60_hf   = glucoseAt(curveHF,   60);

        assertThat(gAt60_hf)
                .as("At t=60 min, slower absorption (tMaxG×3) must yield lower G than fast absorption. "
                    + "Base G=%.2f, HF G=%.2f", gAt60_base, gAt60_hf)
                .isLessThan(gAt60_base);
    }

    @Test
    @DisplayName("buildWarmState replays Qgut drain with the same kAbsEff as forward integration")
    void warmStateReplay_usesSameKAbsEffAsForwardIntegration_forASlowMeal() {
        // Slow meal: tMaxG x3 -> kAbsEff = K_ABS / 3 (much slower Qgut drain).
        double hfTMaxG = DallaManGutModel.BASE_T_MAX_G_MIN * 3.0;
        HovorkaParameters hfP = paramsWithTMaxG(hfTMaxG);

        // Reference: continuous run starting at the meal time.
        CarbsEntry mealAtZero = CarbsEntry.builder().timestamp(NOW).carbs(60.0).build();
        List<PredictionPointDTO> reference = service.buildPredictionPath(
                hfP, 5.5, NOW, List.of(mealAtZero), List.of(), List.of(), USER_ID, 120);

        // Replay: same meal, but "now" is 60 min after the meal -> buildWarmState replays
        // the Dalla Man gut ODE for 60 min before the forward integration begins.
        LocalDateTime laterNow = NOW.plusMinutes(60);
        List<PredictionPointDTO> replay = service.buildPredictionPath(
                hfP, 5.5, laterNow, List.of(mealAtZero), List.of(), List.of(), USER_ID, 60);

        // Qgut (and thus carbAbsorptionEffect) is decoupled from the glucose compartments,
        // so "60 min after the meal" should report the same absorption effect whether
        // reached via continuous forward integration (reference @ t=65) or via
        // warm-up replay + 5 min forward (replay @ t=5).
        double refEffectAt65   = carbEffectAt(reference, 65);
        double replayEffectAt5 = carbEffectAt(replay, 5);

        assertThat(replayEffectAt5)
                .as("Warm-up replay must drain Qgut with the same kAbsEff as forward "
                    + "integration. reference(t=65min from meal)=%.4f, "
                    + "replay(t=5min after 60min warm-up)=%.4f",
                    refEffectAt65, replayEffectAt5)
                .isCloseTo(refEffectAt65, org.assertj.core.data.Percentage.withPercentage(20));
    }

    @Test
    @DisplayName("same-tMaxG params produce the same curve (K_ABS scaling is deterministic)")
    void sameTMaxG_identicalCurves() {
        double tMaxG = DallaManGutModel.BASE_T_MAX_G_MIN * 2.0;
        CarbsEntry meal = CarbsEntry.builder().timestamp(NOW).carbs(50.0).build();

        List<PredictionPointDTO> curve1 = service.buildPredictionPath(
                paramsWithTMaxG(tMaxG), 6.0, NOW,
                List.of(meal), List.of(), List.of(), USER_ID, 240);
        List<PredictionPointDTO> curve2 = service.buildPredictionPath(
                paramsWithTMaxG(tMaxG), 6.0, NOW,
                List.of(meal), List.of(), List.of(), USER_ID, 240);

        assertThat(curve1).hasSameSizeAs(curve2);
        for (int i = 0; i < curve1.size(); i++) {
            assertThat(curve1.get(i).getPredictedGlucose())
                    .isEqualTo(curve2.get(i).getPredictedGlucose());
        }
    }

    // ---
    // Regression guard: EGP suppression still active when basal IS logged
    // ---

    @Test
    void noCobNoIob_longActingLogged_plateauEgpSuppression_glucoseAlsoStaysFlat() {
        // A reference basal (0.3 U/kg = 21 U at 70 kg) 6h ago -> suppressionCurve returns PEAK_X3_BASAL (0.40).
        // A smaller log is only that fraction of the peak and is not this guard.
        // egpNow = EGP0 * (1 - 0.40) ≈ f01 -> steady state -> glucose flat.
        // This guards that the EGP suppression path still works correctly after the fix.
        double g0 = 7.2;

        che.glucosemonitorbe.entity.Note longActing = new che.glucosemonitorbe.entity.Note();
        longActing.setTimestamp(NOW.minusHours(6));
        longActing.setInsulin(21.0);
        longActing.setType(che.glucosemonitorbe.entity.Note.TYPE_LONG_ACTING);

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(), List.of(), List.of(longActing),
                USER_ID, 240);

        assertThat(curve).isNotEmpty();
        curve.forEach(pt ->
                assertThat(pt.getPredictedGlucose())
                        .as("G at %s (basal logged 6h ago)", pt.getTimestamp())
                        .isBetween(5.7, 8.7));
    }

    // ---
    // Regression guard: logging today's long-acting dose must not itself trigger
    // a rising forecast
    // ---

    @Test
    void noCobNoIob_longActingLoggedMinutesAgo_doesNotTriggerRise() {
        // A long-acting (Tresiba) note injected 42 min ago. Before the fix, the ramp-up
        // arm of suppressionCurve() returned ~0.14 (instead of the plateau 0.40), so
        // egpNow > f01 and the forecast rose by several mmol/L over 4 h - even though
        // the user just took their normal daily basal dose.
        //
        // After the fix: a freshly logged dose is in the plateau region from t=0,
        // so egpNow ≈ f01 and glucose stays flat - same as the no-notes default.
        double g0 = 4.6;

        che.glucosemonitorbe.entity.Note longActing = new che.glucosemonitorbe.entity.Note();
        longActing.setTimestamp(NOW.minusMinutes(42));
        longActing.setInsulin(22.0);
        longActing.setType(che.glucosemonitorbe.entity.Note.TYPE_LONG_ACTING);

        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(), List.of(), List.of(longActing),
                USER_ID, 240);

        assertThat(curve).isNotEmpty();
        curve.forEach(pt ->
                assertThat(pt.getPredictedGlucose())
                        .as("G at %s (basal logged 42min ago)", pt.getTimestamp())
                        .isBetween(3.1, 6.1));   // g0 ± 1.5 mmol/L
    }

    // ---
    // Helpers
    // ---

    /** Build params with a given tMaxG and all other fields at population defaults. */
    private HovorkaParameters paramsWithTMaxG(double tMaxG) {
        double weight = 70.0;
        double egp0 = HovorkaParameters.EGP0_PER_KG * weight;
        return new HovorkaParameters(
                HovorkaParameters.VG_PER_KG  * weight,
                HovorkaParameters.F01_PER_KG * weight,
                HovorkaParameters.F01_PER_KG * weight,   // egpNet = f01 (steady state)
                egp0,
                HovorkaParameters.K12_POP,
                HovorkaParameters.K21_POP,
                tMaxG, 0.80, 2.2, weight);
    }

    // ---
    // Warm-up threading: an already-logged meal must carry its GI and its protein/fat into
    // the model, exactly as a meal timestamped a minute into the future does. Before the fix
    // buildFutureGiTimeline / buildFutureProtFatTimeline skipped anything with minsAgo > 0 and
    // buildWarmState hard-coded activeGI=70 with protFatGut=0, so every meal the user had
    // actually logged was modelled as a generic GI-70 pure-carb meal.
    // ---

    /** Meal {@code minsAgo} minutes in the past, with optional GI and protein/fat. */
    private CarbsEntry pastMeal(int minsAgo, double carbs, Integer gi, Double protein, Double fat) {
        CarbsEntry entry = CarbsEntry.builder()
                .timestamp(NOW.minusMinutes(minsAgo))
                .carbs(carbs)
                .build();
        if (gi != null) entry.setEstimatedGi(gi.doubleValue());
        entry.setProtein(protein);
        entry.setFat(fat);
        return entry;
    }

    private List<PredictionPointDTO> curveFor(CarbsEntry meal) {
        return service.buildPredictionPath(params, 6.0, NOW,
                List.of(meal), List.of(), List.of(), USER_ID, 240);
    }

    @Test
    @DisplayName("a logged meal's glycemic index changes the curve")
    void pastMealGlycemicIndexReachesTheModel() {
        double lowGi  = glucoseAt(curveFor(pastMeal(30, 50, 40, null, null)), 120);
        double highGi = glucoseAt(curveFor(pastMeal(30, 50, 100, null, null)), 120);

        assertThat(highGi)
                .as("GI 100 must absorb faster than GI 40 by the 2h mark, but the warm-up "
                        + "hard-coded GI 70 for every past meal")
                .isGreaterThan(lowGi + 0.3);
    }

    @Test
    @DisplayName("a logged meal's protein and fat change the curve")
    void pastMealProteinAndFatReachTheModel() {
        double pureCarb = glucoseAt(curveFor(pastMeal(30, 50, null, null, null)), 120);
        double withFpu  = glucoseAt(curveFor(pastMeal(30, 50, null, 40.0, 60.0)), 120);

        assertThat(withFpu)
                .as("40g protein + 60g fat must slow absorption, but the warm-up never loaded "
                        + "protFatGut so past meals carried no macros at all")
                .isLessThan(pureCarb - 0.3);
    }

    @Test
    @DisplayName("a meal with the reference meal's share of protein and fat absorbs like its carbs alone")
    void referenceMixedMealAbsorbsAtThePublishedRates() {
        // 80 g of carbs carries 391 kcal of protein+fat in the reference meal; 30 g + 30 g is 390.
        List<PredictionPointDTO> plain = curveFor(pastMeal(30, 80, null, null, null));
        List<PredictionPointDTO> mixed = curveFor(pastMeal(30, 80, null, 30.0, 30.0));
        for (int minute : new int[]{30, 60, 120, 240}) {
            assertThat(glucoseAt(mixed, minute)).as("+%d min", minute).isEqualTo(glucoseAt(plain, minute));
        }
    }

    @Test
    @DisplayName("a carb-free protein and fat first course still slows the carbs that follow")
    void proteinFatFirstCourseSlowsTheFollowingMeal() {
        CarbsEntry pasta = pastMeal(30, 50, null, null, null);
        CarbsEntry eggs = pastMeal(50, 0, null, 30.0, 30.0);
        double alone = glucoseAt(curveFor(pasta), 120);
        double afterEggs = glucoseAt(service.buildPredictionPath(params, 6.0, NOW,
                List.of(eggs, pasta), List.of(), List.of(), USER_ID, 240), 120);
        assertThat(afterEggs).isLessThan(alone - 0.3);
    }

    @Test
    @DisplayName("a meal one minute old predicts like the same meal one minute ahead")
    void mealJustLoggedMatchesMealJustAhead() {
        CarbsEntry ahead = CarbsEntry.builder()
                .timestamp(NOW.plusMinutes(1))
                .carbs(60.0)
                .build();
        ahead.setProtein(30.0);
        ahead.setFat(30.0);

        double justLogged = glucoseAt(curveFor(pastMeal(1, 60, null, 30.0, 30.0)), 240);
        double justAhead  = glucoseAt(curveFor(ahead), 240);

        assertThat(justLogged)
                .as("shifting one identical meal's timestamp by two minutes across 'now' must "
                        + "not change the 4h forecast; it used to swing it by ~12 mmol/L")
                .isCloseTo(justAhead, within(0.5));
    }

    @Test
    @DisplayName("a carb meal with no bolus never predicts a fall below baseline")
    void mealWithoutInsulinNeverPredictsHypo() {
        double g0 = 6.0;
        List<PredictionPointDTO> curve = service.buildPredictionPath(
                params, g0, NOW,
                List.of(pastMeal(30, 60, null, 30.0, 30.0)),
                List.of(), List.of(), USER_ID, 240);

        double nadir = curve.stream()
                .mapToDouble(PredictionPointDTO::getPredictedGlucose)
                .min().orElse(g0);
        assertThat(nadir)
                .as("60g carbs with 30g protein + 30g fat and no insulin at all must not drive "
                        + "the forecast down; the uncalibrated incretin gain took it to 2.2")
                .isGreaterThanOrEqualTo(g0 - 0.2);
    }

    @Test
    @DisplayName("a rising CGM trend lifts the 15-minute forecast; the first point still leaves from the reading")
    void risingTrendLiftsTheShortForecast() {
        List<PredictionPointDTO> flat = forecastWithTrend(0.0);
        List<PredictionPointDTO> rising = forecastWithTrend(0.1);
        assertThat(glucoseAt(rising, 15)).isGreaterThan(glucoseAt(flat, 15) + 0.4);
        assertThat(glucoseAt(rising, 5)).isLessThan(6.7);
    }

    private List<PredictionPointDTO> forecastWithTrend(double trend) {
        // Rapid IOB (4.5 h, 55 min) comes from the setUp stub, which strict stubs require every test to use.
        return service.buildPredictionPath(
                params, insulinPrefsService.getRapidIobParameters(USER_ID), null, 6.0, NOW,
                List.of(), List.of(), List.of(), USER_ID, 30,
                ActivityProvider.NONE, BasalInsulinResolver.DEFAULT_DURATION_HOURS,
                ActivityGains.NEUTRAL, 1.0, trend);
    }

    /** Index of the prediction point with the highest glucose value [minutes from NOW]. */
    private int peakMinute(List<PredictionPointDTO> curve) {
        return curve.stream()
                .max(Comparator.comparingDouble(PredictionPointDTO::getPredictedGlucose))
                .map(pt -> (int) java.time.Duration.between(NOW, pt.getTimestamp()).toMinutes())
                .orElse(0);
    }

    /** Predicted glucose at exactly t = minutesFromNow, or NaN if the point is not emitted. */
    private double glucoseAt(List<PredictionPointDTO> curve, int minutesFromNow) {
        return curve.stream()
                .filter(pt -> pt.getTimestamp().equals(NOW.plusMinutes(minutesFromNow)))
                .mapToDouble(PredictionPointDTO::getPredictedGlucose)
                .findFirst().orElse(Double.NaN);
    }

    /** Carb absorption effect at t = minutesFromStart of the curve, or NaN if not emitted. */
    private double carbEffectAt(List<PredictionPointDTO> curve, int minutesFromStart) {
        LocalDateTime start = curve.get(0).getTimestamp().minusMinutes(5); // first point is at +5min
        return curve.stream()
                .filter(pt -> pt.getTimestamp().equals(start.plusMinutes(minutesFromStart)))
                .mapToDouble(PredictionPointDTO::getCarbAbsorptionEffect)
                .findFirst().orElse(Double.NaN);
    }
}
