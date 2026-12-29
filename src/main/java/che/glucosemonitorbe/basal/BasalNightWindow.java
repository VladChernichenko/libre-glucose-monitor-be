package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.basal.BasalNightVerdict.Point;
import che.glucosemonitorbe.basal.BasalNightVerdict.Verdict;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.glycemic.GlycemicEventDetector;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.sick.SickProfile;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Finds the part of one night that only the long-acting insulin was acting on. All times, of notes,
 * readings and sick spans, are the user's local wall time.
 */
public final class BasalNightWindow {

    /** Why a night cannot be counted. {@link #code} is what the API sends. */
    public enum Blocker {
        LATE_MEAL_OR_DOSE, ACTIVITY, SENSOR_GAP, SICK, NO_BASAL_DOSE;

        public String code() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * The user's rapid-insulin curves and carb settings.
     *
     * @param curveByCode curve of the insulin a dose records; may be null, or return null, for {@code rapid}
     * @param settings    carbs-on-board settings
     */
    public record InsulinContext(RapidInsulinIobParameters rapid,
                                 Function<String, RapidInsulinIobParameters> curveByCode,
                                 UserSettingsDTO settings) {}

    /** The stretch judged, from its first reading to its last. */
    public record Span(LocalDateTime from, LocalDateTime to, double startMmol, double endMmol) {
        public double hours() {
            return Duration.between(from, to).toMinutes() / 60.0;
        }
    }

    /**
     * @param span     empty when the night is rejected
     * @param verdict  {@code UNUSABLE} when rejected, and also for a clean span that says nothing
     *                 (a hump, or a rise after a low earlier in the night)
     * @param blockers why the night is rejected, empty for a clean one
     * @param lowSeen  a reading under 3.9 anywhere in 22:00-09:00, set for rejected nights too
     */
    public record Result(Optional<Span> span, Verdict verdict, Set<Blocker> blockers, boolean lowSeen) {}

    private static final int FROM_HOUR = 22;
    private static final int TO_HOUR = 9;
    /** Activity or a hypo treatment from this hour of the evening on still acts on the night. */
    private static final int EVENING_HOUR = 18;
    private static final Duration MIN_SPAN = Duration.ofHours(5);
    private static final double MAX_IOB_UNITS = 0.2;
    private static final double MAX_COB_GRAMS = 2.0;

    /** The app's own carbs-on-board model; its settings service is unused when settings are passed in. */
    private static final CarbsOnBoardService COB = new CarbsOnBoardService(null);

    private BasalNightWindow() {}

    /**
     * The longest clean span of at least 5 h in the night that starts on the evening of {@code night}.
     *
     * @param notes the user's notes from at least a day before {@code night} to the morning after it
     * @param cgm   readings covering the night, in any order; others are ignored
     */
    public static Result cleanSpan(LocalDate night, List<Note> notes, List<Point> cgm,
                                   InsulinContext insulin, SickProfile sick) {
        LocalDateTime from = night.atTime(FROM_HOUR, 0);
        LocalDateTime to = night.plusDays(1).atTime(TO_HOUR, 0);
        List<Note> logged = notes.stream().filter(n -> n.getTimestamp() != null).toList();
        List<Point> readings = cgm.stream()
                .filter(p -> !p.at().isBefore(from) && !p.at().isAfter(to))
                .sorted(Comparator.comparing(Point::at)).toList();
        boolean lowSeen = readings.stream().anyMatch(BasalNightWindow::isLow);

        Set<Blocker> blockers = wholeNightBlockers(night, from, to, logged, sick);
        List<List<Point>> quiet = quietStretches(from, to, logged, insulin).stream()
                .filter(s -> Duration.between(s.from(), s.to()).compareTo(MIN_SPAN) >= 0)
                .map(s -> readings.stream()
                        .filter(p -> !p.at().isBefore(s.from()) && !p.at().isAfter(s.to())).toList())
                .toList();
        List<Point> chosen = List.of();
        if (quiet.isEmpty()) {
            blockers.add(Blocker.LATE_MEAL_OR_DOSE);
        } else {
            // A low counts even where the sensor has holes; anything else needs an unbroken stretch.
            chosen = quiet.stream().filter(s -> s.stream().anyMatch(BasalNightWindow::isLow)).findFirst()
                    .orElseGet(() -> longestUnbroken(quiet));
            if (chosen.isEmpty()) blockers.add(Blocker.SENSOR_GAP);
        }
        if (!blockers.isEmpty()) {
            return new Result(Optional.empty(), Verdict.UNUSABLE, Collections.unmodifiableSet(blockers), lowSeen);
        }
        Verdict verdict = BasalNightVerdict.of(chosen);
        // A night with a low never argues for more insulin, wherever in the night the low was.
        if (verdict == Verdict.RISING && lowSeen) verdict = Verdict.UNUSABLE;
        Point first = chosen.getFirst();
        Point last = chosen.getLast();
        return new Result(Optional.of(new Span(first.at(), last.at(), first.mmol(), last.mmol())),
                verdict, Set.of(), lowSeen);
    }

    private static boolean isLow(Point p) {
        return p.mmol() < BasalNightVerdict.LOW_MMOL;
    }

    private static Set<Blocker> wholeNightBlockers(LocalDate night, LocalDateTime from, LocalDateTime to,
                                                   List<Note> notes, SickProfile sick) {
        Set<Blocker> blockers = EnumSet.noneOf(Blocker.class);
        LocalDateTime evening = night.atTime(EVENING_HOUR, 0);
        for (Note n : notes) {
            LocalDateTime at = n.getTimestamp();
            if (at.isAfter(to)) continue;
            int activeMin = n.isActivity() && n.getDurationMin() != null ? n.getDurationMin() : 0;
            if (n.isActivity() && !at.plusMinutes(activeMin).isBefore(evening)) blockers.add(Blocker.ACTIVITY);
            // A treated hypo is food in the night; the API has no code of its own for it.
            if (n.isHypoTreatment() && !at.isBefore(evening)) blockers.add(Blocker.LATE_MEAL_OR_DOSE);
        }
        for (LocalDateTime t = from; !t.isAfter(to); t = t.plusMinutes(1)) {
            if (sick.excludedFromLearning(t)) {
                blockers.add(Blocker.SICK);
                break;
            }
        }
        // Once a day may be a morning or a bedtime dose: either is logged on the night's date or soon after.
        boolean dosed = notes.stream().anyMatch(n -> n.isLongActing() && units(n) > 0
                && !n.getTimestamp().isBefore(night.atStartOfDay())
                && n.getTimestamp().isBefore(night.plusDays(1).atTime(5, 0)));
        if (!dosed) blockers.add(Blocker.NO_BASAL_DOSE);
        return blockers;
    }

    private record Stretch(LocalDateTime from, LocalDateTime to) {}

    /** The stretches of the night, to the minute, with next to no rapid insulin or carbs on board. */
    private static List<Stretch> quietStretches(LocalDateTime from, LocalDateTime to, List<Note> notes,
                                                InsulinContext insulin) {
        List<Note> doses = notes.stream().filter(n -> !n.isLongActing() && units(n) > 0).toList();
        List<CarbsEntry> eaten = notes.stream()
                .filter(n -> n.getCarbs() != null && n.getCarbs() > 0)
                .map(GlycemicEventDetector::toCarbsEntry).toList();
        List<Stretch> stretches = new ArrayList<>();
        LocalDateTime start = null;
        for (LocalDateTime t = from; !t.isAfter(to); t = t.plusMinutes(1)) {
            boolean quiet = iob(doses, t, insulin) < MAX_IOB_UNITS
                    && COB.calculateTotalCarbsOnBoard(eaten, t, insulin.settings()) < MAX_COB_GRAMS;
            if (quiet && start == null) start = t;
            if (!quiet && start != null) {
                stretches.add(new Stretch(start, t.minusMinutes(1)));
                start = null;
            }
        }
        if (start != null) stretches.add(new Stretch(start, to));
        return stretches;
    }

    private static double iob(List<Note> doses, LocalDateTime at, InsulinContext insulin) {
        double total = 0;
        for (Note dose : doses) {
            if (dose.getTimestamp().isAfter(at)) continue;
            RapidInsulinIobParameters own = insulin.curveByCode() == null
                    ? null : insulin.curveByCode().apply(dose.getInsulinCode());
            RapidInsulinIobParameters curve = own != null ? own : insulin.rapid();
            total += InsulinCalculatorService.iobOpenApsExponential(units(dose),
                    Duration.between(dose.getTimestamp(), at).toMinutes(), curve.diaHours(), curve.peakMinutes());
        }
        return total;
    }

    private static double units(Note n) {
        return n.getInsulin() == null ? 0 : n.getInsulin();
    }

    /** The longest run of at least 5 h with no sensor gap, or nothing. */
    private static List<Point> longestUnbroken(List<List<Point>> stretches) {
        List<Point> best = List.of();
        Duration longest = Duration.ZERO;
        for (List<Point> readings : stretches) {
            int runStart = 0;
            for (int i = 1; i <= readings.size(); i++) {
                if (i < readings.size() && !BasalNightVerdict.gapBetween(readings.get(i - 1), readings.get(i))) {
                    continue;
                }
                Duration length = Duration.between(readings.get(runStart).at(), readings.get(i - 1).at());
                if (length.compareTo(MIN_SPAN) >= 0 && length.compareTo(longest) > 0) {
                    best = readings.subList(runStart, i);
                    longest = length;
                }
                runStart = i;
            }
        }
        return best;
    }
}
