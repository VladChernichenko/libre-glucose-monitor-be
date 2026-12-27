package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.assistant.episode.Situation;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.InsulinCalculationRequest;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.exception.DosingRefusalReason;
import che.glucosemonitorbe.exception.DosingRefusedException;
import che.glucosemonitorbe.hovorka.ProteinGluconeogenesis;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.GlycemicPatternMatchingService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import che.glucosemonitorbe.service.observer.HypoThresholds;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Builds the meal card: nutrition ranges, the dose (the calculator's, with target and IOB from the
 * user's own settings and logged insulin, then re-aimed so the card's own forecast lands on target at
 * meal + 4 h, raised by at most the carbs on board at the window's ratio) and the dashboard-forecast pause. Without a fresh CGM reading
 * only the nutrition is returned, and the same while the forecast is not reliable enough to show
 * ({@link DosingRefusalReason#FORECAST_UNRELIABLE}). A calculator refusal surfaces as {@code refusalCode} with no pause.
 * A dose whose own forecast (insulin on board + the meal + this dose) goes below
 * {@link HypoThresholds#HYPO_MMOL} is withheld as {@link DosingRefusalReason#FORECAST_LOW}; the pause
 * stays on the plan so the card and the reply can show how low it goes.
 * A plan with a dose may carry the history-dose banner (spec 6.6), priced with the calculator's own terms.
 */
@Service
public class MealPlanService {

    /** The dose is rounded DOWN to this step. */
    static final double DOSE_STEP = 0.5;
    /**
     * How many times the dose is re-aimed at its own forecast's 4 h landing. The calculator's dose is
     * the first guess; the forecast (insulin and carbs on board, timing, the meal's absorption) moves it
     * by (landing - target) / ISF, because the goal is always to land on target. Lowering is free; a raise
     * above the calculator's dose is capped by {@link #raiseCap}.
     */
    static final int LANDING_STEPS = 2;

    private final CgmFreshnessService freshness;
    private final GlucoseCalculationsService calculations;
    private final InsulinCalculatorService calculator;
    private final PreBolusPauseOptimizer optimizer;
    private final GlycemicPatternMatchingService patterns;
    private final UserSettingsService settings;
    private final HistoryDoseService history;
    private final CarbsOnBoardService cob;
    private final FeatureToggleConfig toggles;
    private final Clock clock;

    @Autowired
    public MealPlanService(CgmFreshnessService freshness, GlucoseCalculationsService calculations,
                           InsulinCalculatorService calculator, PreBolusPauseOptimizer optimizer,
                           GlycemicPatternMatchingService patterns, UserSettingsService settings,
                           HistoryDoseService history, CarbsOnBoardService cob,
                           FeatureToggleConfig toggles) {
        this(freshness, calculations, calculator, optimizer, patterns, settings, history, cob, toggles,
                Clock.systemUTC());
    }

    MealPlanService(CgmFreshnessService freshness, GlucoseCalculationsService calculations,
                    InsulinCalculatorService calculator, PreBolusPauseOptimizer optimizer,
                    GlycemicPatternMatchingService patterns, UserSettingsService settings,
                    HistoryDoseService history, CarbsOnBoardService cob,
                    FeatureToggleConfig toggles, Clock clock) {
        this.freshness = freshness;
        this.calculations = calculations;
        this.calculator = calculator;
        this.optimizer = optimizer;
        this.patterns = patterns;
        this.settings = settings;
        this.history = history;
        this.cob = cob;
        this.toggles = toggles;
        this.clock = clock;
    }

    /** @param now the user's wall time (calculator meal windows, optimizer); freshness uses the clock. */
    public MealPlan plan(UUID userId, NutritionSnapshot n, LocalDateTime now) {
        // a borrowed GI shapes the dose, so the card must say so
        return planIgnoringGiProvenance(userId, n, now).withGiBorrowedFoods(n.getGiBorrowedFoods());
    }

    private MealPlan planIgnoringGiProvenance(UUID userId, NutritionSnapshot n, LocalDateTime now) {
        if (n.getPatternName() == null) {
            patterns.enrich(n);
        }
        Double conf = n.getConfidence();
        if (conf != null && (!Double.isFinite(conf) || conf < 0.0 || conf > 1.0)) {
            conf = null; // unusable confidence = widest band
        }
        double carbs = v(n.getTotalCarbs());
        double fat = v(n.getFat());
        double protein = v(n.getProtein());
        double fiber = v(n.getFiber());
        NutritionRange rc = NutritionRange.of(carbs, conf);
        NutritionRange rf = NutritionRange.of(fat, conf);
        NutritionRange rp = NutritionRange.of(protein, conf);
        NutritionRange rfi = NutritionRange.of(fiber, conf);
        String label = n.getPatternName();

        if (invalid(n.getTotalCarbs()) || invalid(n.getFat()) || invalid(n.getProtein()) || invalid(n.getFiber())) {
            // A negative meal would cancel a correction; never reach the calculator with it.
            NutritionRange zero = new NutritionRange(0, 0, 0);
            return new MealPlan(zero, zero, zero, zero, n.getEstimatedGi(), label, null,
                    DosingRefusalReason.INVALID_INPUT.name(), null, false);
        }

        Optional<CgmReadingDTO> reading = freshness.freshReading(userId, clock.instant());
        if (reading.isEmpty()) {
            return new MealPlan(rc, rf, rp, rfi, n.getEstimatedGi(), label, null, null, null, true);
        }
        double glucose = reading.get().mmol();

        UserSettingsDTO s = settings.getUserSettings(userId);
        double target = s != null && s.getTargetGlucoseMmol() != null ? s.getTargetGlucoseMmol()
                : UserSettingsDTO.DEFAULT_TARGET_GLUCOSE_MMOL;

        // No dose, pause or history dose until the forecast behind them can be trusted.
        GlucoseCalculationsService.ForecastTrust trust = calculations.forecastTrust(userId, now, glucose);
        if (!trust.shown()) {
            return new MealPlan(rc, rf, rp, rfi, n.getEstimatedGi(), label, null,
                    DosingRefusalReason.FORECAST_UNRELIABLE.name(), null, false);
        }

        GlucoseCalculationsService.ActiveCobIobInputs inputs = calculations.activeCobIobInputs(userId, now);
        double iob = calculator.calculateTotalActiveInsulin(inputs.insulinEntries(), now,
                inputs.rapidIob().diaHours(), inputs.rapidIob().peakMinutes());
        iob = Math.round(iob * 100.0) / 100.0;

        double dose;
        try {
            double raw = calculator.calculateRecommendedInsulin(InsulinCalculationRequest.builder()
                    .carbs(carbs + proteinCarbEquivalent(carbs, protein))
                    .currentGlucose(glucose)
                    .targetGlucose(target)
                    .activeInsulin(iob)
                    .userId(userId.toString())
                    .clientTimeInfo(ClientTimeInfo.builder().timestamp(now.toString()).build())
                    .build()).getRecommendedInsulin();
            dose = Math.floor(Math.max(0.0, raw) / DOSE_STEP + 1e-9) * DOSE_STEP;
        } catch (DosingRefusedException e) {
            return new MealPlan(rc, rf, rp, rfi, n.getEstimatedGi(), label, null, e.getReason().name(), null, false);
        }

        MealMacros macros = new MealMacros(carbs, fat, protein, fiber, n.getEstimatedGi(),
                n.getFoodMassBreakdown());
        PauseChoice pause = optimizer.choose(userId, now, glucose, dose, macros);
        Double isfNow = s == null ? null : s.getEffectiveIsf(now);
        if (s != null && isfNow != null && Double.isFinite(isfNow) && isfNow > 0) {
            // The landing is 4 h out: raise the dose towards it only when the forecast is right that far.
            double cap = trust.upTo4h() ? raiseCap(dose, inputs, s, now) : dose;
            for (int step = 0; step < LANDING_STEPS; step++) {
                Double landing = reAimLanding(userId, now, glucose, dose, macros, pause);
                if (landing == null) break;
                double aimed = Math.min(cap,
                        Math.floor(Math.max(0.0, dose + (landing - target) / isfNow) / DOSE_STEP + 1e-9) * DOSE_STEP);
                if (aimed == dose) break;
                if (aimed > calculator.maxBolusUnits(s)) {
                    return new MealPlan(rc, rf, rp, rfi, n.getEstimatedGi(), label, null,
                            DosingRefusalReason.DOSE_EXCEEDS_MAX_BOLUS.name(), null, false);
                }
                dose = aimed;
                pause = optimizer.choose(userId, now, glucose, dose, macros);
            }
        }
        if (dose > 0 && pause != null && pause.min() != null && pause.min() < HypoThresholds.HYPO_MMOL) {
            // The calculator only sees carbs, glucose and IOB; the forecast also sees when they act.
            return new MealPlan(rc, rf, rp, rfi, n.getEstimatedGi(), label, null,
                    DosingRefusalReason.FORECAST_LOW.name(), pause, false);
        }
        HistoryDose banner = historyDose(userId, n, macros, now, glucose, target, iob, dose, s);
        return new MealPlan(rc, rf, rp, rfi, n.getEstimatedGi(), label, dose, null, pause, false, banner);
    }

    /**
     * The most the landing re-aim may give: the calculator's dose plus the carbs still on board at the
     * window's g/U, rounded down. The calculator subtracts all insulin on board, including the part those
     * carbs still need, so that is the only gap the forecast may fill. 2026-11-29: a rising CGM after
     * soup and a biscuit (23 g on board) was carried forward by the forecast on top of the same COB, and
     * re-aimed the calculator's 4 U to 11 U; capped, 6 U. No ratio for the window: no raise.
     */
    private double raiseCap(double calculatorDose, GlucoseCalculationsService.ActiveCobIobInputs inputs,
                            UserSettingsDTO s, LocalDateTime now) {
        Double gpu = s.getEffectiveGramsPerUnit(now);
        if (gpu == null || !Double.isFinite(gpu) || gpu <= 0) return calculatorDose;
        double onBoard = cob.calculateTotalCarbsOnBoard(inputs.carbsEntries(), now, s);
        if (!Double.isFinite(onBoard) || onBoard <= 0) return calculatorDose;
        return Math.floor((calculatorDose + onBoard / gpu) / DOSE_STEP + 1e-9) * DOSE_STEP;
    }

    /**
     * The landing the dose is re-aimed at. With switch C on it always comes from a forecast without
     * personal food factors, whether or not this meal has a breakdown: the pause curve also applies
     * factors to stored meals of the last hours, so a food's learned strength (this meal's or an earlier
     * one's) never moves the dose; the floor and low checks still use the personal curve. With C off,
     * the pause curve's, as before.
     */
    private Double reAimLanding(UUID userId, LocalDateTime now, double glucose, double dose, MealMacros macros,
                                PauseChoice pause) {
        if (pause == null || !toggles.isPersonalFoodResponseEnabled()) {
            return landing(pause);
        }
        double g = PreBolusPauseOptimizer.landing(optimizer.forecastDose(userId, now, glucose, dose, macros,
                pause.pauseMinutes() == null ? 0 : pause.pauseMinutes(), false));
        return Double.isFinite(g) ? g : null;
    }

    /** Where the card's forecast ends (meal + 4 h); null without a curve. */
    private static Double landing(PauseChoice pause) {
        double g = pause == null ? Double.NaN : PreBolusPauseOptimizer.landing(pause.curve());
        return Double.isFinite(g) ? g : null;
    }

    /**
     * The slow-carb equivalent of the meal's protein that the dashboard forecast adds at meal + 2 h
     * ({@link ProteinGluconeogenesis}), so the dose covers the same glucose the card's curve shows.
     * 0 for a meal without carbs (the forecast drops a carb-less prospective meal, protein and all)
     * and below {@link ProteinGluconeogenesis#MIN_EQUIV_G}, exactly where the forecast adds nothing.
     * Fat is not converted: the forecast models it as gastric delay only.
     */
    public static double proteinCarbEquivalent(double carbs, double protein) {
        if (!(carbs > 0)) return 0.0;
        double equiv = ProteinGluconeogenesis.equivalentCarbs(protein, ProteinGluconeogenesis.GLUCOGENIC_FRACTION);
        return equiv < ProteinGluconeogenesis.MIN_EQUIV_G ? 0.0 : equiv;
    }

    /** Only for a real dose; correction and IOB are exactly the terms the calculator just applied. */
    private HistoryDose historyDose(UUID userId, NutritionSnapshot n, MealMacros macros, LocalDateTime now,
                                    double glucose, double target, double iob, double dose, UserSettingsDTO s) {
        if (!(dose > 0) || s == null) return null;
        Double isfNow = s.getEffectiveIsf(now);
        if (isfNow == null || !Double.isFinite(isfNow) || isfNow <= 0) return null;
        double correction = (glucose - target) / isfNow;
        Situation situation = new Situation(foodText(n), macros.withoutFoods(), now.getHour() * 60 + now.getMinute(),
                glucose, iob, 0);
        return history.evaluate(userId, situation, dose, correction, iob, macros.carbs()).orElse(null);
    }

    private static String foodText(NutritionSnapshot n) {
        if (n.getFoodMassBreakdown() != null) {
            String labels = n.getFoodMassBreakdown().stream().filter(Objects::nonNull)
                    .map(NutritionSnapshot.FoodMassBreakdown::getLabel).filter(MealPlanService::present)
                    .collect(Collectors.joining(", "));
            if (!labels.isEmpty()) return labels;
        }
        List<String> foods = n.getNormalizedFoods();
        if (foods != null) {
            String joined = foods.stream().filter(MealPlanService::present).collect(Collectors.joining(", "));
            if (!joined.isEmpty()) return joined;
        }
        return present(n.getPatternName()) ? n.getPatternName() : "meal";
    }

    private static boolean present(String v) {
        return v != null && !v.isBlank();
    }

    private static boolean invalid(Double d) {
        return d != null && (!Double.isFinite(d) || d < 0.0);
    }

    private static double v(Double d) {
        return d == null ? 0.0 : d;
    }
}
