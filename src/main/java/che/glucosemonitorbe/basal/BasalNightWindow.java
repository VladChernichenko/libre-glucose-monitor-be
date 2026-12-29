package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.basal.BasalNightVerdict.Point;
import che.glucosemonitorbe.basal.BasalNightVerdict.Verdict;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.service.CarbsOnBoardService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.sick.SickProfile;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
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
     * The user's rapid-insulin curves, carb settings and clock.
     *
     * @param curveByCode curve of the insulin a dose records; may be null, or return null, for {@code rapid}
     * @param settings    carbs-on-board settings
     * @param carbs       {@code NoteToCarbsEntryMapper::toCarbsEntry}, so nutrition profiles count
     * @param zone        the zone the wall times are on
     */
    public record InsulinContext(RapidInsulinIobParameters rapid,
                                 Function<String, RapidInsulinIobParameters> curveByCode,
                                 UserSettingsDTO settings,
                                 Function<Note, CarbsEntry> carbs,
                                 ZoneId zone) {}

    /** The stretch judged, from its first reading to its last. */
    public record Span(LocalDateTime from, LocalDateTime to, double startMmol, double endMmol) {
        public double hours() {
            return Duration.between(from, to).toMinutes() / 60.0;
        }
    }

    /**
     * @param span     empty when the night is rejected
     * @param verdict  {@code UNUSABLE} when rejected, and also for a clean span that says nothing
     *                 (a hump, or a rise after a low or a sensor gap earlier in the night)
     * @param blockers why the night is rejected; empty for a clean one, and for a skipped
     *                 clock-change night, which has no span either
     * @param lowSeen  a reading under 3.9 anywhere in 18:00-09:00, set for rejected nights too
     */
    public record Result(Optional<Span> span, Verdict verdict, Set<Blocker> blockers, boolean lowSeen) {}

    private static final int FROM_HOUR = 22;
    private static final int TO_HOUR = 9;
    /** Activity or a hypo treatment from this hour of the evening on still acts on the night. */
    private static final int EVENING_HOUR = 18;
    private static final Duration MIN_SPAN = Duration.ofHours(5);
    private static final double MAX_IOB_UNITS = 0.2;
    private static final double MAX_COB_GRAMS = 2.0;
    /** A shorter carb duration setting would hide carbs from the check. */
    private static final int MIN_COB_DURATION_MIN = 240;
    /** As would a shorter half-life: a night meal would read as absorbed within minutes. */
    private static final int MIN_CARB_HALF_LIFE_MIN = 30;
    /** Share of the usual daily long-acting amount that has to be on board. */
    private static final double MIN_BASAL_SHARE = 0.8;
    /** A once-a-day dose is missed once the last one is older than this. */
    private static final Duration BASAL_OVERDUE = Duration.ofHours(26);
    private static final BasalInsulinResolver BASAL = new BasalInsulinResolver();

    /** The app's own carbs-on-board model; its settings service is unused when settings are passed in. */
    private static final CarbsOnBoardService COB = new CarbsOnBoardService(null);

    private BasalNightWindow() {}

    /**
     * The longest clean span of at least 5 h in the night that starts on the evening of {@code night}.
     *
     * @param notes the user's notes from at least 56 h before 22:00 to 09:00 the next morning
     * @param cgm   readings from 18:00 to 09:00, in any order; others are ignored
     */
    public static Result cleanSpan(LocalDate night, List<Note> notes, List<Point> cgm,
                                   InsulinContext insulin, SickProfile sick) {
        LocalDateTime from = night.atTime(FROM_HOUR, 0);
        LocalDateTime to = night.plusDays(1).atTime(TO_HOUR, 0);
        List<Note> logged = notes.stream().filter(n -> n.getTimestamp() != null).toList();
        LocalDateTime evening = night.atTime(EVENING_HOUR, 0);
        List<Point> sinceEvening = cgm.stream()
                .filter(p -> !p.at().isBefore(evening) && !p.at().isAfter(to))
                .sorted(Comparator.comparing(Point::at)).toList();
        boolean lowSeen = sinceEvening.stream().anyMatch(BasalNightWindow::isLow);
        // Wall-clock arithmetic is an hour out across a clock change: skip such a night.
        if (!insulin.zone().getRules().getOffset(evening).equals(insulin.zone().getRules().getOffset(to))) {
            return new Result(Optional.empty(), Verdict.UNUSABLE, Set.of(), lowSeen);
        }
        List<Point> readings = sinceEvening.stream().filter(p -> !p.at().isBefore(from)).toList();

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
        boolean dosed = chosen.isEmpty() ? dosed(logged, from, from, to)
                : dosed(logged, from, chosen.getFirst().at(), chosen.getLast().at());
        if (!dosed) blockers.add(Blocker.NO_BASAL_DOSE);
        if (!blockers.isEmpty()) {
            return new Result(Optional.empty(), Verdict.UNUSABLE, Collections.unmodifiableSet(blockers), lowSeen);
        }
        Verdict verdict = BasalNightVerdict.of(chosen);
        // More insulin is only argued for by a night seen whole: no low since the evening, and no
        // hole in the sensor since 22:00 that could have hidden one.
        if (verdict == Verdict.RISING && (lowSeen || hasGap(from, readings, chosen.getLast().at()))) {
            verdict = Verdict.UNUSABLE;
        }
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
        return blockers;
    }

    private static boolean hasGap(LocalDateTime from, List<Point> readings, LocalDateTime to) {
        Point last = new Point(from, 0);
        for (Point p : readings) {
            if (p.at().isAfter(to)) break;
            if (BasalNightVerdict.gapBetween(last, p)) return true;
            last = p;
        }
        return false;
    }

    /**
     * Whether the usual long-acting amount was on board: injected in the day before the span starts,
     * and never overdue between 22:00 and its end.
     */
    private static boolean dosed(List<Note> notes, LocalDateTime nightFrom, LocalDateTime start,
                                 LocalDateTime end) {
        List<Note> doses = notes.stream().filter(n -> n.isLongActing() && units(n) > 0).toList();
        LocalDateTime oldest = start.minusHours(BasalInsulinResolver.LOOKBACK_HOURS);
        double usual = BASAL.usualDailyUnits(
                doses.stream().filter(n -> !n.getTimestamp().isBefore(oldest)).toList(), start);
        double needed = MIN_BASAL_SHARE * usual - 1e-9;
        if (usual <= 0 || unitsWithin(doses, start, Duration.ofHours(24).minusMinutes(1)) < needed) return false;
        // Coverage only drops when a dose turns overdue, so those moments and the ends are enough.
        List<LocalDateTime> moments = new ArrayList<>(List.of(nightFrom, end));
        doses.stream().map(n -> n.getTimestamp().plus(BASAL_OVERDUE).plusMinutes(1))
                .filter(t -> t.isAfter(nightFrom) && t.isBefore(end))
                .forEach(moments::add);
        return moments.stream().allMatch(t -> unitsWithin(doses, t, BASAL_OVERDUE) >= needed);
    }

    private static double unitsWithin(List<Note> doses, LocalDateTime at, Duration back) {
        return doses.stream()
                .filter(n -> !n.getTimestamp().isAfter(at) && !n.getTimestamp().isBefore(at.minus(back)))
                .mapToDouble(BasalNightWindow::units).sum();
    }

    private record Stretch(LocalDateTime from, LocalDateTime to) {}

    /**
     * The stretches of the night, to the minute, with next to no rapid insulin or carbs on board. A
     * long-acting dose starts a new one: a span is judged against the dose taken before it.
     */
    private static List<Stretch> quietStretches(LocalDateTime from, LocalDateTime to, List<Note> notes,
                                                InsulinContext insulin) {
        List<Note> doses = notes.stream().filter(n -> !n.isLongActing() && units(n) > 0).toList();
        List<CarbsEntry> eaten = notes.stream()
                .filter(n -> n.getCarbs() != null && n.getCarbs() > 0)
                .map(insulin.carbs()).toList();
        UserSettingsDTO carbSettings = usableCarbSettings(insulin.settings());
        List<Stretch> stretches = new ArrayList<>();
        LocalDateTime start = null;
        for (LocalDateTime t = from; !t.isAfter(to); t = t.plusMinutes(1)) {
            LocalDateTime minute = t;
            if (start != null && notes.stream().anyMatch(n -> n.isLongActing() && units(n) > 0
                    && !n.getTimestamp().isAfter(minute) && n.getTimestamp().isAfter(minute.minusMinutes(1)))) {
                stretches.add(new Stretch(start, t.minusMinutes(1)));
                start = null;
            }
            boolean quiet = iob(doses, t, insulin) < MAX_IOB_UNITS
                    && COB.calculateTotalCarbsOnBoard(eaten, t, carbSettings) < MAX_COB_GRAMS;
            if (quiet && start == null) start = t;
            if (!quiet && start != null) {
                stretches.add(new Stretch(start, t.minusMinutes(1)));
                start = null;
            }
        }
        if (start != null) stretches.add(new Stretch(start, to));
        return stretches;
    }

    /** The user's carb settings, with any that would switch the check off left to the defaults. */
    private static UserSettingsDTO usableCarbSettings(UserSettingsDTO settings) {
        UserSettingsDTO usable = new UserSettingsDTO();
        Integer halfLife = settings.getCarbHalfLife();
        Integer duration = settings.getMaxCOBDuration();
        usable.setCarbHalfLife(halfLife != null && halfLife >= MIN_CARB_HALF_LIFE_MIN ? halfLife : null);
        usable.setMaxCOBDuration(duration != null && duration >= MIN_COB_DURATION_MIN ? duration : null);
        return usable;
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
