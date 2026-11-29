package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.ProspectiveNoteDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import che.glucosemonitorbe.service.prebolus.PreBolusContext;
import che.glucosemonitorbe.service.prebolus.PreBolusResolver;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * The single pre-bolus pause engine (spec §6.4 step 3), on the dashboard forecast: each candidate
 * pause is one {@link GlucoseCalculationsService#calculateGlucoseData} call with the dose taken now
 * and the meal at now + pause (negative {@code minutesAgo}), so the pause, the meal card's curve and
 * the dashboard come from one computation.
 *
 * <ul>
 *   <li>A pre-bolus already in flight ({@link PreBolusResolver}): no new pause; the forecast has the
 *       meal now and, when the calculator still asks for a top-up, that top-up now (the logged dose is
 *       already in the notes). The top-up is the calculator's, so it is never floor-rejected here, but
 *       the curve, peak and min include it.</li>
 *   <li>Otherwise every candidate in {@link #CANDIDATES} is scored by {@link #timeWeightedMeanCost};
 *       a candidate whose forecast does not reach its meal + {@link #POST_MEAL_MINUTES} (the EMPIRICAL
 *       engine ignores the asked path length) or whose minimum is under {@link #MIN_FLOOR} is rejected;
 *       ties go to the shorter pause, and so does a shorter pause whose meal peak is within
 *       {@link #SIGNIFICANT_PEAK_GAIN} of the winner's (not worth the wait). If all are rejected: no pause (eat now), and the reason says why.</li>
 * </ul>
 * The cost moved here unchanged from the deleted {@code GlucosePredictService}.
 */
@Service
public class PreBolusPauseOptimizer {

    /** Longest pre-bolus pause ever suggested [min]: 30 min was too long to wait in practice. */
    static final int MAX_PAUSE_MINUTES = 15;
    static final int[] CANDIDATES = {0, 5, 10, MAX_PAUSE_MINUTES};
    /** No candidate may forecast below this [mmol/L]. */
    static final double MIN_FLOOR = 4.5;

    static final double TARGET_GLUCOSE = 5.5;
    /**
     * A longer pause must lower the meal peak ({@link #postMealPeak}) by at least this much against a
     * shorter one to be worth the wait [mmol/L]; otherwise the shortest such pause wins, for convenience.
     * 2026-11-27: 15 min was suggested for borsch at 5.4 mmol/L for a 0.2 mmol/L lower peak.
     */
    static final double SIGNIFICANT_PEAK_GAIN = 0.5;
    /** Predicted glucose below this [mmol/L] is treated as a hypo and penalised hard. */
    static final double HYPO_THRESHOLD = 3.9;
    /** Extra quadratic penalty weight applied per (3.9 − G)² below the hypo threshold. */
    static final double HYPO_PENALTY_WEIGHT = 50.0;
    /** Mild multiplier for points between the hypo threshold and target (low side of 5.5). */
    static final double LOW_SIDE_WEIGHT = 2.0;
    /** Every candidate is judged over this many minutes after its own meal (as the old engine did). */
    static final int POST_MEAL_MINUTES = 240;
    /** The card's peak is the highest point in this window after the meal (the meal spike) [min]. */
    static final int POST_MEAL_PEAK_MINUTES = 120;
    /**
     * Path asked of the dashboard forecast: past the longest pause plus its window. Beyond 4 h the
     * forecast grid is 10 min, so an exact 255 would end at 250 and reject the 15-min pause as short.
     */
    static final int PATH_MINUTES = POST_MEAL_MINUTES + 30;
    /** Notes searched for a pre-bolus in flight; the resolver itself caps its age at 2 h. */
    private static final int LOOKBACK_HOURS = 8;
    /** An unlabeled bolus this recent, with no meal after it, is the meal's bolus given first. */
    static final Duration UNLABELED_BOLUS_WINDOW = Duration.ofMinutes(60);
    /** A bolus the user labelled a correction is plain IOB, never a pre-bolus. */
    static final String CORRECTION_LABEL = "correction";

    private final GlucoseCalculationsService calculations;
    private final PreBolusResolver preBolusResolver;
    private final NoteRepository notes;
    private final UserService users;
    private final ObjectMapper objectMapper;

    public PreBolusPauseOptimizer(GlucoseCalculationsService calculations, PreBolusResolver preBolusResolver,
                                  NoteRepository notes, UserService users, ObjectMapper objectMapper) {
        this.calculations = calculations;
        this.preBolusResolver = preBolusResolver;
        this.notes = notes;
        this.users = users;
        this.objectMapper = objectMapper;
    }

    /**
     * @param now            the user's local wall time (as the dashboard's ClientTimeInfo)
     * @param currentGlucose [mmol/L]
     * @param doseUnits      the meal bolus [U], taken now; 0 or less = no dose, only pause 0 is scored
     * @param meal           carbs 0 or less = nothing to time: no pause, and the curve is the dose alone
     */
    public PauseChoice choose(UUID userId, LocalDateTime now, double currentGlucose, double doseUnits,
                              MealMacros meal) {
        String username = users.getUserById(userId).getUsername();
        String nutritionJson = nutritionJson(meal);
        Double dose = doseUnits > 0 ? doseUnits : null;

        if (meal.carbs() <= 0) {
            // The forecast drops a prospective meal without carbs, so every candidate would be
            // "insulin, no meal": there is no pause to choose.
            List<PredictionPointDTO> curve = forecast(username, now, currentGlucose, dose, null, null, 0).curve();
            return choice(null, curve, "No carbs, so no pre-bolus pause.", null);
        }

        List<Note> recent = notes.findByUserIdAndTimestampBetween(userId, now.minusHours(LOOKBACK_HOURS), now);
        Optional<PreBolusContext> inFlight = preBolusResolver.resolve(null, recent, now)
                .or(() -> unlabeledBolus(recent, now));
        if (inFlight.isPresent()) {
            PreBolusContext ctx = inFlight.get();
            // A calculator top-up is shown in the curve it would produce (meal now, top-up now).
            List<PredictionPointDTO> curve = forecast(username, now, currentGlucose, dose, meal, nutritionJson, 0).curve();
            String topUp = dose == null ? "" : String.format(Locale.ROOT, " and the %.1f U top-up now", dose);
            return new PauseChoice(null, curve, finite(postMealPeak(curve, now)), finite(min(curve)), String.format(Locale.ROOT,
                    "A pre-bolus of %.1f U is already in flight (%d min ago), so no waiting before the meal; the forecast has the meal now%s.",
                    ctx.units(), ctx.elapsedMinutes(), topUp), true);
        }

        List<PredictionPointDTO> eatNow = null;
        Integer bestPause = null;
        List<PredictionPointDTO> bestCurve = null;
        double bestCost = Double.MAX_VALUE;
        double lowestMin = Double.MAX_VALUE;
        boolean anyShort = false;
        List<Integer> validPauses = new ArrayList<>();
        List<List<PredictionPointDTO>> validCurves = new ArrayList<>();
        for (int pause : CANDIDATES) {
            if (dose == null && pause > 0) break;
            Forecast f = forecast(username, now, currentGlucose, dose, meal, nutritionJson, pause);
            List<PredictionPointDTO> curve = f.curve();
            if (pause == 0) eatNow = curve;
            if (!f.reachesMealPlus240()) { // the floor could not be checked over the whole 240 min
                if (!curve.isEmpty()) anyShort = true;
                continue;
            }
            double min = min(curve);
            if (!Double.isNaN(min)) lowestMin = Math.min(lowestMin, min);
            if (Double.isNaN(min) || min < MIN_FLOOR) continue; // an empty forecast never wins
            validPauses.add(pause);
            validCurves.add(curve);
            double cost = timeWeightedMeanCost(curve, currentGlucose);
            if (cost < bestCost) { // strict: a tie keeps the shorter pause
                bestCost = cost;
                bestPause = pause;
                bestCurve = curve;
            }
        }

        if (bestPause == null && lowestMin == Double.MAX_VALUE && anyShort) {
            String reason = String.format(Locale.ROOT, dose == null
                    ? "The forecast does not reach %d min after the meal, so the %.1f mmol/L floor cannot be checked."
                    : "No forecast reaches %d min after the meal, so the %.1f mmol/L floor cannot be checked: no pre-bolus pause, eat now.",
                    POST_MEAL_MINUTES, MIN_FLOOR);
            return choice(null, eatNow, reason, now);
        }
        if (bestPause == null) {
            String lowest = lowestMin == Double.MAX_VALUE ? ""
                    : String.format(Locale.ROOT, " (lowest %.1f)", lowestMin);
            String reason = dose == null
                    ? String.format(Locale.ROOT, "Eating now forecasts a low under %.1f mmol/L%s.", MIN_FLOOR, lowest)
                    : String.format(Locale.ROOT,
                            "Every pause from 0 to %d min forecasts a low under %.1f mmol/L%s, so no pre-bolus pause: eat now.",
                            MAX_PAUSE_MINUTES, MIN_FLOOR, lowest);
            return choice(null, eatNow, reason, now);
        }
        // Convenience: the shortest pause whose meal peak is within SIGNIFICANT_PEAK_GAIN of the best one's.
        double bestPeak = postMealPeak(bestCurve, now.plusMinutes(bestPause));
        for (int i = 0; i < validPauses.size() && validPauses.get(i) < bestPause; i++) {
            double peak = postMealPeak(validCurves.get(i), now.plusMinutes(validPauses.get(i)));
            if (!Double.isNaN(peak) && peak - bestPeak < SIGNIFICANT_PEAK_GAIN) {
                bestPause = validPauses.get(i);
                bestCurve = validCurves.get(i);
                break;
            }
        }
        PauseChoice chosen = choice(bestPause, bestCurve, null, now.plusMinutes(bestPause));
        String reason = dose == null
                ? "No dose, so no pause."
                : String.format(Locale.ROOT, (bestPause == 0
                                ? "Eat now"
                                : "Wait %1$d min before eating: it lowers the meal peak")
                                + ".%2$s",
                        bestPause, forecastSentence(chosen.curve(), now.plusMinutes(bestPause)));
        return new PauseChoice(chosen.pauseMinutes(), chosen.curve(), chosen.peak(), chosen.min(), reason);
    }

    /** Below this gap [mmol/L] the +4 h value reads as "still" at the peak, not "back to". */
    static final double BACK_TO_GAP = 0.5;
    /** A dip after the peak is named only when it goes this far [mmol/L] under the +4 h value. */
    static final double DIP_GAP = 0.3;

    /**
     * The card's forecast in plain words, with a leading space; empty without a finite peak or landing.
     * 2026-11-29: "forecast 6.2 to 15.2, 6.2 at +4 h" read oddly; now "Peak about 15.2, back to 6.2 by +4 h."
     * The peak is the meal spike ({@link #postMealPeak}); a dip after it is named when it goes clearly
     * under where the curve ends.
     */
    static String forecastSentence(List<PredictionPointDTO> curve, LocalDateTime mealAt) {
        double peak = postMealPeak(curve, mealAt);
        double land = landing(curve);
        if (!Double.isFinite(peak) || !Double.isFinite(land)) return "";
        if (land > peak + 0.05) {
            return String.format(Locale.ROOT, " Meal peak about %.1f, then up to %.1f by +4 h.", peak, land);
        }
        if (peak - land < BACK_TO_GAP) {
            return String.format(Locale.ROOT, " Peak about %.1f, still %.1f at +4 h.", peak, land);
        }
        double dip = dipAfterPeak(curve, mealAt, peak);
        if (Double.isFinite(dip) && dip < land - DIP_GAP) {
            return String.format(Locale.ROOT, " Peak about %.1f, dipping to %.1f, then %.1f at +4 h.", peak, dip, land);
        }
        return String.format(Locale.ROOT, " Peak about %.1f, back to %.1f by +4 h.", peak, land);
    }

    /** Lowest point after the meal peak's time; NaN when none. */
    private static double dipAfterPeak(List<PredictionPointDTO> curve, LocalDateTime mealAt, double peak) {
        LocalDateTime peakAt = curve.stream()
                .filter(p -> p.getPredictedGlucose() != null && p.getTimestamp() != null
                        && !p.getTimestamp().isBefore(mealAt) && p.getPredictedGlucose() == peak)
                .map(PredictionPointDTO::getTimestamp).findFirst().orElse(mealAt);
        return curve.stream()
                .filter(p -> p.getPredictedGlucose() != null && p.getTimestamp() != null
                        && p.getTimestamp().isAfter(peakAt))
                .mapToDouble(PredictionPointDTO::getPredictedGlucose).min().orElse(Double.NaN);
    }

    /**
     * Inverted flow: the user injected first (a plain insulin note, no carbs, no "pre-bolus" label)
     * and only then photographs the meal. That insulin is already counted in the calculator's IOB, so
     * it is the pre-bolus: no new pause. A note labelled "Correction" never counts. Only a bolus within {@link #UNLABELED_BOLUS_WINDOW} with no
     * meal logged at or after it counts; older insulin is plain IOB.
     */
    static Optional<PreBolusContext> unlabeledBolus(List<Note> recent, LocalDateTime now) {
        if (recent == null) return Optional.empty();
        Optional<Note> latest = recent.stream()
                .filter(n -> n.getTimestamp() != null && !n.getTimestamp().isAfter(now))
                .filter(n -> n.getInsulin() != null && n.getInsulin() > 0 && !n.isLongActing())
                .filter(n -> n.getCarbs() == null || n.getCarbs() <= 0)
                // The user said what it was: a correction for a high, not this meal's bolus.
                .filter(n -> !CORRECTION_LABEL.equalsIgnoreCase(n.getMeal() == null ? "" : n.getMeal().strip()))
                .filter(n -> Duration.between(n.getTimestamp(), now).compareTo(UNLABELED_BOLUS_WINDOW) <= 0)
                .max(Comparator.comparing(Note::getTimestamp));
        if (latest.isEmpty()) return Optional.empty();
        LocalDateTime t = latest.get().getTimestamp();
        boolean mealAfter = recent.stream().anyMatch(n -> n.getTimestamp() != null
                && n.getCarbs() != null && n.getCarbs() > 0 && !n.getTimestamp().isBefore(t));
        if (mealAfter) return Optional.empty();
        return Optional.of(new PreBolusContext(t, latest.get().getInsulin(),
                (int) Duration.between(t, now).toMinutes(), PreBolusContext.Source.DETECTED));
    }

    // -- forecast ----------------------------------------------------------------------------

    /**
     * The forecast for one given dose and pause, with no pause search and no in-flight lookup: the
     * dose now (none if 0 or less), the meal at now + {@code pauseMinutes} (none without carbs), cropped
     * to now + pause + {@link #POST_MEAL_MINUTES} exactly as each candidate in {@link #choose} is.
     * Used for the history banner's second curve and the low re-check of a chosen dose.
     */
    public List<PredictionPointDTO> forecastDose(UUID userId, LocalDateTime now, double currentGlucose,
                                                 double doseUnits, MealMacros meal, int pauseMinutes) {
        String username = users.getUserById(userId).getUsername();
        Double dose = doseUnits > 0 ? doseUnits : null;
        if (meal == null || meal.carbs() <= 0) {
            return forecast(username, now, currentGlucose, dose, null, null, 0).curve();
        }
        return forecast(username, now, currentGlucose, dose, meal, nutritionJson(meal), pauseMinutes).curve();
    }

    /**
     * A cropped forecast, and whether the uncropped path reached now + pause + {@link #POST_MEAL_MINUTES}
     * (a path that stops earlier, e.g. the EMPIRICAL engine's fixed horizon, leaves the tail unchecked).
     */
    private record Forecast(List<PredictionPointDTO> curve, boolean reachesMealPlus240) {}

    /**
     * The dashboard forecast with {@code dose} now (none if null) and the meal (none if null) at
     * now + pause, asked for {@link #PATH_MINUTES} and cropped to now + pause + {@link #POST_MEAL_MINUTES},
     * so each candidate is scored and floor-checked over the same 240 min after its own meal.
     */
    private Forecast forecast(String username, LocalDateTime now, double currentGlucose,
                                              Double dose, MealMacros meal, String nutritionJson, int pause) {
        List<ProspectiveNoteDTO> prospective = new ArrayList<>();
        if (dose != null) {
            prospective.add(ProspectiveNoteDTO.builder().insulin(dose).minutesAgo(0).build());
        }
        if (meal != null) {
            prospective.add(ProspectiveNoteDTO.builder()
                    .carbs(meal.carbs())
                    .nutritionProfileJson(nutritionJson)
                    .minutesAgo(-pause)
                    .build());
        }
        // Carrying prospective notes, this never computes carb advice.
        List<PredictionPointDTO> path = calculations.calculateGlucoseData(GlucoseCalculationsRequest.builder()
                .userId(username) // resolved by username
                .currentGlucose(currentGlucose)
                // timestamp only: no timezone, so this internal run never rewrites the user's zone
                .clientTimeInfo(ClientTimeInfo.builder().timestamp(now.toString()).build())
                .prospectiveNotes(prospective)
                .predictionPathMinutes(PATH_MINUTES)
                .build()).getPredictionPath();
        if (path == null) return new Forecast(List.of(), false);
        LocalDateTime until = now.plusMinutes(pause + POST_MEAL_MINUTES);
        boolean reaches = path.stream().map(PredictionPointDTO::getTimestamp)
                .anyMatch(t -> t != null && !t.isBefore(until));
        return new Forecast(path.stream()
                .filter(p -> p.getTimestamp() == null || !p.getTimestamp().isAfter(until))
                .toList(), reaches);
    }

    private String nutritionJson(MealMacros meal) {
        try {
            return objectMapper.writeValueAsString(NutritionSnapshot.builder()
                    .totalCarbs(meal.carbs())
                    .fat(meal.fat())
                    .protein(meal.protein())
                    .fiber(meal.fiber())
                    .estimatedGi(meal.gi())
                    .build());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialise meal macros", e);
        }
    }

    /** {@code mealAt} null (no meal): the peak is the whole curve's. */
    private static PauseChoice choice(Integer pause, List<PredictionPointDTO> curve, String reason,
                                      LocalDateTime mealAt) {
        double peak = mealAt == null ? peak(curve) : postMealPeak(curve, mealAt);
        return new PauseChoice(pause, curve, finite(peak), finite(min(curve)), reason);
    }

    /** Null for NaN or infinity: the card's JSON must never carry "NaN". */
    private static Double finite(double v) {
        return Double.isFinite(v) ? v : null;
    }

    /** Lowest predicted point; NaN for an empty curve. */
    static double min(List<PredictionPointDTO> curve) {
        return curve.stream().map(PredictionPointDTO::getPredictedGlucose).filter(g -> g != null)
                .mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
    }

    /**
     * Highest predicted point from the meal to {@link #POST_MEAL_PEAK_MINUTES} after it: the meal spike
     * that a pre-bolus pause blunts. The 4 h maximum is usually the late tail, which every pause shares,
     * so it hid the pause's effect (60 g GI 75: 0 vs 15 min moved the 1 h value 8.9 to 7.8, the 4 h max
     * 9.6 to 9.5). Falls back to {@link #peak} when no point lies in that window.
     */
    static double postMealPeak(List<PredictionPointDTO> curve, LocalDateTime mealAt) {
        LocalDateTime until = mealAt.plusMinutes(POST_MEAL_PEAK_MINUTES);
        double windowed = curve.stream()
                .filter(p -> p.getPredictedGlucose() != null && p.getTimestamp() != null
                        && !p.getTimestamp().isBefore(mealAt) && !p.getTimestamp().isAfter(until))
                .mapToDouble(PredictionPointDTO::getPredictedGlucose).max().orElse(Double.NaN);
        return Double.isNaN(windowed) ? peak(curve) : windowed;
    }

    /** The curve's last point (meal + 4 h); NaN for an empty curve. */
    static double landing(List<PredictionPointDTO> curve) {
        if (curve == null || curve.isEmpty()) return Double.NaN;
        Double g = curve.get(curve.size() - 1).getPredictedGlucose();
        return g == null ? Double.NaN : g;
    }

    /** Highest predicted point; NaN for an empty curve. */
    static double peak(List<PredictionPointDTO> curve) {
        return curve.stream().map(PredictionPointDTO::getPredictedGlucose).filter(g -> g != null)
                .mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
    }

    // -- cost (moved from GlucosePredictService) ----------------------------------------------

    /**
     * Trapezoidal time-weighted mean of {@link #pointPenalty} over a candidate's curve:
     * {@code Σ ½(cᵢ + cᵢ₊₁)·Δtᵢ / (t_last − t_first)}. Time-weighted because the ODE grid is not
     * uniform (5 min below 4 h, 10 min beyond), so a per-sample mean would weigh the sparse tail at
     * half its duration. Every point from the injection onward counts, including the pre-meal
     * interval where an over-long pre-bolus does its damage. A window with fewer than two usable
     * points, or no time span, scores {@link Double#MAX_VALUE}: a degenerate window must never win.
     */
    static double timeWeightedMeanCost(List<PredictionPointDTO> sim, double fallbackGlucose) {
        if (sim == null || sim.size() < 2) {
            return Double.MAX_VALUE;
        }
        List<PredictionPointDTO> pts = sim.stream()
                .filter(p -> p.getTimestamp() != null)
                .sorted(Comparator.comparing(PredictionPointDTO::getTimestamp))
                .toList();
        if (pts.size() < 2) {
            return Double.MAX_VALUE;
        }
        double spanMin = minutesBetween(pts.get(0).getTimestamp(), pts.get(pts.size() - 1).getTimestamp());
        if (spanMin <= 0) {
            return Double.MAX_VALUE;
        }
        double integral = 0.0;
        double prevCost = pointPenalty(pts.get(0), fallbackGlucose);
        for (int i = 1; i < pts.size(); i++) {
            double cost = pointPenalty(pts.get(i), fallbackGlucose);
            double dt = minutesBetween(pts.get(i - 1).getTimestamp(), pts.get(i).getTimestamp());
            integral += 0.5 * (prevCost + cost) * dt;
            prevCost = cost;
        }
        return integral / spanMin;
    }

    /**
     * Squared deviation from {@link #TARGET_GLUCOSE}, asymmetric: ×{@link #LOW_SIDE_WEIGHT} between
     * the hypo threshold and target, plus {@link #HYPO_PENALTY_WEIGHT}·(3.9 − G)² below 3.9.
     */
    static double pointPenalty(PredictionPointDTO pt, double fallbackGlucose) {
        double g = pt.getPredictedGlucose() != null ? pt.getPredictedGlucose() : fallbackGlucose;
        double err = g - TARGET_GLUCOSE;
        double base = err * err;
        if (g < HYPO_THRESHOLD) {
            double below = HYPO_THRESHOLD - g;
            base += HYPO_PENALTY_WEIGHT * below * below;
        } else if (g < TARGET_GLUCOSE) {
            base *= LOW_SIDE_WEIGHT;
        }
        return base;
    }

    private static double minutesBetween(LocalDateTime from, LocalDateTime to) {
        return Duration.between(from, to).toNanos() / 60_000_000_000.0;
    }
}
