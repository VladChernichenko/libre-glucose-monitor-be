package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.dto.PredictionPointDTO;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Picks the pre-bolus pause among forecast candidates. Today's rule (switch off): lowest
 * {@link #timeWeightedMeanCost}, ties to the shorter pause, then the shortest pause whose meal peak is
 * within {@link PreBolusPauseOptimizer#SIGNIFICANT_PEAK_GAIN} of the winner's. Tight-range mode
 * (switch on): lowest {@link TightRangeWaitScore#score}, ties to the lower meal peak then the shorter
 * pause, and a shorter pause also wins when it loses less than {@link #SIGNIFICANT_TIGHT_GAIN_MIN}
 * minutes in the tight range. Candidates whose forecast does not reach meal + 240 min, or whose
 * minimum is NaN or under {@link PreBolusPauseOptimizer#MIN_FLOOR}, never win in either mode.
 */
final class PauseDecision {

    /** A longer wait must add at least this many minutes in the tight range to be worth it [min]. */
    static final double SIGNIFICANT_TIGHT_GAIN_MIN = 10.0;
    private static final double SCORE_TIE = 1e-9;

    static final double TARGET_GLUCOSE = 5.5;
    /** Predicted glucose below this [mmol/L] is treated as a hypo and penalised hard. */
    static final double HYPO_THRESHOLD = 3.9;
    /** Extra quadratic penalty weight applied per (3.9 − G)² below the hypo threshold. */
    static final double HYPO_PENALTY_WEIGHT = 50.0;
    /** Mild multiplier for points between the hypo threshold and target (low side of 5.5). */
    static final double LOW_SIDE_WEIGHT = 2.0;

    private PauseDecision() {}

    /** One forecast per pause, ascending; {@code reaches}: the uncropped path covered meal + 240 min. */
    record Candidate(int pause, List<PredictionPointDTO> curve, boolean reaches) {}

    /**
     * The chosen pause (null when no candidate is valid) and what kept it over the shorter waits:
     * {@code tightRangeDecided} is true only in tight-range mode, when a shorter valid wait came within
     * {@link PreBolusPauseOptimizer#SIGNIFICANT_PEAK_GAIN} of the best meal peak and lost on minutes in the
     * tight range; otherwise the meal peak decided (always so with the switch off).
     */
    record Decision(Integer pause, boolean tightRangeDecided) {}

    /** The chosen pause, or null when no candidate is valid. */
    static Integer decide(List<Candidate> candidates, LocalDateTime now, double currentGlucose, boolean tightRange) {
        return decision(candidates, now, currentGlucose, tightRange).pause();
    }

    /** As {@link #decide}, with the criterion that kept the chosen wait over the shorter ones. */
    static Decision decision(List<Candidate> candidates, LocalDateTime now, double currentGlucose,
                             boolean tightRange) {
        Integer bestPause = null;
        List<PredictionPointDTO> bestCurve = null;
        double bestCost = Double.MAX_VALUE;
        double bestPeak = Double.NaN;
        List<Integer> validPauses = new ArrayList<>();
        List<List<PredictionPointDTO>> validCurves = new ArrayList<>();
        for (Candidate cd : candidates) {
            if (!cd.reaches()) continue;
            double min = PreBolusPauseOptimizer.min(cd.curve());
            if (Double.isNaN(min) || min < PreBolusPauseOptimizer.MIN_FLOOR) continue; // an empty forecast never wins
            validPauses.add(cd.pause());
            validCurves.add(cd.curve());
            LocalDateTime mealAt = now.plusMinutes(cd.pause());
            if (tightRange) {
                double cost = TightRangeWaitScore.score(cd.curve(), mealAt);
                double peak = PreBolusPauseOptimizer.postMealPeak(cd.curve(), mealAt);
                boolean better = bestPause == null || cost < bestCost - SCORE_TIE
                        || (Math.abs(cost - bestCost) <= SCORE_TIE && peak < bestPeak); // equal: shorter kept
                if (better) {
                    bestCost = cost;
                    bestPeak = peak;
                    bestPause = cd.pause();
                    bestCurve = cd.curve();
                }
            } else {
                double cost = timeWeightedMeanCost(cd.curve(), currentGlucose);
                if (cost < bestCost) { // strict: a tie keeps the shorter pause
                    bestCost = cost;
                    bestPause = cd.pause();
                    bestCurve = cd.curve();
                }
            }
        }
        if (bestPause == null) return new Decision(null, false);
        // Convenience: the shortest pause whose meal peak is within SIGNIFICANT_PEAK_GAIN of the best one's
        // (and, in tight-range mode, that loses less than SIGNIFICANT_TIGHT_GAIN_MIN tight minutes).
        LocalDateTime bestMeal = now.plusMinutes(bestPause);
        double peakOfBest = PreBolusPauseOptimizer.postMealPeak(bestCurve, bestMeal);
        boolean tightRangeDecided = false;   // a shorter wait was passed over on tight-range minutes alone
        for (int i = 0; i < validPauses.size() && validPauses.get(i) < bestPause; i++) {
            LocalDateTime shortMeal = now.plusMinutes(validPauses.get(i));
            double peak = PreBolusPauseOptimizer.postMealPeak(validCurves.get(i), shortMeal);
            if (Double.isNaN(peak) || peak - peakOfBest >= PreBolusPauseOptimizer.SIGNIFICANT_PEAK_GAIN) continue;
            if (tightRange && TightRangeWaitScore.minutesInTightRange(bestCurve, bestMeal)
                    - TightRangeWaitScore.minutesInTightRange(validCurves.get(i), shortMeal)
                    >= SIGNIFICANT_TIGHT_GAIN_MIN) {
                tightRangeDecided = true;
                continue;
            }
            return new Decision(validPauses.get(i), tightRangeDecided);
        }
        return new Decision(bestPause, tightRangeDecided);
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
