package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.backtest.MealReplayHarness;
import che.glucosemonitorbe.backtest.MealReplayHarness.Data;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.entity.Note;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Gate A report: every meal whose pre-bolus wait would change if the tight-range wait scoring
 * (switch A) were on. Switch A stays off until the owner has reviewed this table. Data-gated.
 *
 * <pre>
 * ./gradlew test --tests '*WaitScoringGateTest' -i -Dreplay.dir=$HOME/replay-data/&lt;user&gt;
 * </pre>
 * Meals: carbs &ge; 10 in the 30 days before the last CGM point, with a rapid dose (the earliest one) from
 * 60 min before the meal up to it. At the dose time {@code tb} the candidates 0, 5, 10, 15 min each
 * forecast the notes before {@code tb}, the dose at {@code tb} and the meal moved to {@code tb + pause},
 * cropped to {@code tb + pause + 240}. Gamma absorption, as the live app runs.
 */
class WaitScoringGateTest {

    private static final double MEAL_CARBS_G = 10.0;
    private static final int DAYS = 30;
    private static final int[] PAUSES = {0, 5, 10, 15};
    private static final double FLAG_MIN = 5.0;

    @Test
    void report() throws Exception {
        String dir = System.getProperty("replay.dir");
        Assumptions.assumeTrue(dir != null && Files.isDirectory(Path.of(dir)), "replay.dir not set");
        Data d = MealReplayHarness.load(Path.of(dir));
        Assumptions.assumeFalse(d.cgm().isEmpty() || d.notes().isEmpty(), "no CGM or notes");
        MealReplayHarness.Forecaster f = MealReplayHarness.hovorka(d, true, PreBolusPauseOptimizer.PATH_MINUTES);

        long lastCgmMs = d.cgm().stream().mapToLong(c -> c.epochMs()).max().orElseThrow();
        LocalDateTime lastCgm = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(lastCgmMs), d.zone());
        LocalDateTime from = lastCgm.minusDays(DAYS);

        List<Note> notes = d.notes().stream().sorted(java.util.Comparator.comparing(Note::getTimestamp)).toList();
        int scored = 0, differing = 0, flagged = 0;
        StringBuilder rows = new StringBuilder();
        for (Note meal : notes) {
            if (meal.getCarbs() == null || meal.getCarbs() < MEAL_CARBS_G) continue;
            if (meal.getTimestamp().isBefore(from) || meal.getTimestamp().isAfter(lastCgm)) continue;
            Note dose = firstRapidDose(notes, meal);
            if (dose == null) continue;
            LocalDateTime tb = dose.getTimestamp();
            Double g0 = cgmAt(d, tb);
            if (g0 == null) continue;
            Double earlier = cgmAt(d, tb.minusMinutes(15));
            double trend = earlier == null ? 0.0 : (g0 - earlier) / 15.0;

            List<PauseDecision.Candidate> candidates = new ArrayList<>();
            for (int pause : PAUSES) {
                List<Note> visible = new ArrayList<>();
                for (Note n : notes) {
                    if (n.getTimestamp().isBefore(tb)) visible.add(n);
                }
                Note doseCopy = copy(dose, tb);
                if (dose == meal) { // dose and meal are one note: split it
                    doseCopy.setCarbs(null);
                    doseCopy.setNutritionProfile(null);
                }
                visible.add(doseCopy);
                Note mealCopy = copy(meal, tb.plusMinutes(pause));
                mealCopy.setInsulin(null);
                visible.add(mealCopy);
                visible.sort(java.util.Comparator.comparing(Note::getTimestamp));

                List<PredictionPointDTO> path = f.forecast(tb, g0, trend, visible);
                LocalDateTime until = tb.plusMinutes(pause + 240);
                boolean reaches = path != null && path.stream().map(PredictionPointDTO::getTimestamp)
                        .anyMatch(t -> t != null && !t.isBefore(until));
                List<PredictionPointDTO> curve = path == null ? List.of() : path.stream()
                        .filter(p -> p.getTimestamp() == null || !p.getTimestamp().isAfter(until)).toList();
                candidates.add(new PauseDecision.Candidate(pause, curve, reaches));
            }
            Integer oldWait = PauseDecision.decide(candidates, tb, g0, false);
            Integer newWait = PauseDecision.decide(candidates, tb, g0, true);
            if (oldWait == null || newWait == null) continue;
            scored++;
            if (oldWait.equals(newWait)) continue;
            differing++;
            PauseDecision.Candidate oc = pick(candidates, oldWait), nc = pick(candidates, newWait);
            LocalDateTime oldMeal = tb.plusMinutes(oldWait), newMeal = tb.plusMinutes(newWait);
            double min = PreBolusPauseOptimizer.min(nc.curve());
            boolean flag = newWait > oldWait && min < FLAG_MIN;
            if (flag) flagged++;
            rows.append(String.format(Locale.ROOT,
                    "%s%s  %.0f g %.1f U  wait %d -> %d min  peak0-120 %.1f -> %.1f  tight %.0f -> %.0f min  min %.1f%n",
                    flag ? "FLAG " : "", meal.getTimestamp(), meal.getCarbs(), dose.getInsulin(), oldWait, newWait,
                    PreBolusPauseOptimizer.postMealPeak(oc.curve(), oldMeal),
                    PreBolusPauseOptimizer.postMealPeak(nc.curve(), newMeal),
                    TightRangeWaitScore.minutesInTightRange(oc.curve(), oldMeal),
                    TightRangeWaitScore.minutesInTightRange(nc.curve(), newMeal), min));
        }
        System.out.printf("%n=== Gate A: wait scoring, old vs tight-range (Gamma, last %d days) ===%n%s", DAYS, rows);
        System.out.printf("meals scored %d, differing %d, flagged %d (new wait longer, forecast minimum < %.1f)%n",
                scored, differing, flagged, FLAG_MIN);
        assertTrue(scored > 0, "no meal was scored");
    }

    private static PauseDecision.Candidate pick(List<PauseDecision.Candidate> cs, int pause) {
        return cs.stream().filter(c -> c.pause() == pause).findFirst().orElseThrow();
    }

    /** The earliest rapid dose from 60 min before the meal up to it (the meal's own insulin counts). */
    private static Note firstRapidDose(List<Note> notes, Note meal) {
        LocalDateTime lo = meal.getTimestamp().minusMinutes(60);
        for (Note n : notes) {
            if (n.getTimestamp().isBefore(lo)) continue;
            if (n.getTimestamp().isAfter(meal.getTimestamp())) break;
            if (n.getInsulin() != null && n.getInsulin() > 0 && !n.isLongActing() && !n.isHypoTreatment()) return n;
        }
        return null;
    }

    private static Note copy(Note n, LocalDateTime at) {
        Note c = new Note(n.getUserId(), at, n.getCarbs(), n.getInsulin(), n.getMeal());
        c.setNutritionProfile(n.getNutritionProfile());
        c.setAbsorptionMode(n.getAbsorptionMode());
        c.setType(n.getType());
        c.setInsulinCode(n.getInsulinCode());
        c.setCarbsLow(n.getCarbsLow());
        c.setCarbsHigh(n.getCarbsHigh());
        c.setDetailedInput(n.getDetailedInput());
        c.setInsulinDose(n.getInsulinDose());
        c.setGlucoseLevel(n.getGlucoseLevel());
        return c;
    }

    /** The CGM reading within 2.5 min of {@code t}, nearest first; null when there is none. */
    private static Double cgmAt(Data d, LocalDateTime t) {
        long target = t.atZone(d.zone()).toInstant().toEpochMilli();
        var best = d.cgm().stream().filter(c -> Math.abs(c.epochMs() - target) <= 150_000L)
                .min(java.util.Comparator.comparingLong(c -> Math.abs(c.epochMs() - target)));
        return best.map(c -> c.mmol()).orElse(null);
    }
}
