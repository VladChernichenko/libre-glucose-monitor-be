package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.basal.BasalNightVerdict.Point;
import che.glucosemonitorbe.basal.BasalNightVerdict.Verdict;
import che.glucosemonitorbe.basal.BasalNightWindow.Blocker;
import che.glucosemonitorbe.basal.BasalNightWindow.InsulinContext;
import che.glucosemonitorbe.basal.BasalNightWindow.Result;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.GlycemicEvent;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.hovorka.BasalInsulinResolver;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.GlycemicEventRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.CgmArtifactFilter;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickProfileService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Judges a user's last {@link #DAYS} finished nights with {@link BasalNightWindow}. */
@Component
public class BasalNightHistory {

    static final int DAYS = 14;
    private static final LocalTime EVENING = LocalTime.of(18, 0);
    private static final LocalTime NIGHT_START = LocalTime.of(22, 0);
    private static final LocalTime NIGHT_END = LocalTime.of(9, 0);
    /** Before the oldest night: what {@link BasalNightWindow} needs, and a day to see a change of dose. */
    private static final Duration NOTES_LOOKBACK = Duration.ofHours(BasalInsulinResolver.LOOKBACK_HOURS + 30);

    /** @param units the long-acting dose the span ran on, the latest one before it; null without a span */
    public record Night(LocalDate date, Result result, Double units) {
        public boolean clean() {
            return result.span().isPresent() && result.verdict() != Verdict.UNUSABLE;
        }
    }

    /**
     * @param nights     every finished night, newest first
     * @param doseChange when the long-acting dose last changed; null if it did not
     * @param lowTonight a reading under 3.9 since 18:00 in a night not finished yet
     */
    public record History(List<Night> nights, LocalDateTime doseChange, boolean lowTonight) {

        /** Clean nights wholly on the current dose, newest first. */
        List<Night> cleanSinceDoseChange() {
            return nights.stream().filter(Night::clean)
                    .filter(n -> doseChange == null || !n.result().span().orElseThrow().from().isBefore(doseChange))
                    .toList();
        }

        /** A low on any night the current dose acted on, rejected nights included. */
        boolean lowSinceDoseChange() {
            return lowTonight || nights.stream()
                    .filter(n -> doseChange == null || n.date().plusDays(1).atTime(NIGHT_END).isAfter(doseChange))
                    .anyMatch(n -> n.result().lowSeen());
        }
    }

    private final CgmReadingRepository cgmRepository;
    private final NoteRepository noteRepository;
    private final GlycemicEventRepository eventRepository;
    private final UserInsulinPreferencesService insulinPreferences;
    private final SickProfileService sickProfileService;
    private final NoteToCarbsEntryMapper carbsMapper;
    private final FeatureToggleConfig toggles;
    private final Clock clock;

    @Autowired
    public BasalNightHistory(CgmReadingRepository cgmRepository, NoteRepository noteRepository,
                             GlycemicEventRepository eventRepository,
                             UserInsulinPreferencesService insulinPreferences, SickProfileService sickProfileService,
                             NoteToCarbsEntryMapper carbsMapper, FeatureToggleConfig toggles) {
        this(cgmRepository, noteRepository, eventRepository, insulinPreferences, sickProfileService, carbsMapper,
                toggles, Clock.systemUTC());
    }

    BasalNightHistory(CgmReadingRepository cgmRepository, NoteRepository noteRepository,
                      GlycemicEventRepository eventRepository, UserInsulinPreferencesService insulinPreferences,
                      SickProfileService sickProfileService, NoteToCarbsEntryMapper carbsMapper,
                      FeatureToggleConfig toggles, Clock clock) {
        this.cgmRepository = cgmRepository;
        this.noteRepository = noteRepository;
        this.eventRepository = eventRepository;
        this.insulinPreferences = insulinPreferences;
        this.sickProfileService = sickProfileService;
        this.carbsMapper = carbsMapper;
        this.toggles = toggles;
        this.clock = clock;
    }

    public History load(UUID userId, UserSettingsDTO settings) {
        ZoneId zone = UserZones.resolve(settings.getTimezone(), settings.getUtcOffsetMinutes());
        LocalDateTime now = UserZones.toWallTime(clock.millis(), zone);
        LocalDate newest = now.toLocalDate().minusDays(now.toLocalTime().isBefore(NIGHT_END) ? 2 : 1);
        LocalDate oldest = newest.minusDays(DAYS - 1);

        List<Point> cgm = CgmArtifactFilter.clean(
                        cgmRepository.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(userId,
                                UserZones.toEpochMs(oldest.atTime(EVENING), zone), clock.millis())).stream()
                .map(r -> new Point(UserZones.toWallTime(r.getDateTimestamp(), zone),
                        r.getSgv() / GlucoseConversion.MGDL_PER_MMOL))
                .toList();
        List<Note> notes = noteRepository.findByUserIdAndTimestampBetween(userId,
                oldest.atTime(NIGHT_START).minus(NOTES_LOOKBACK), now);
        List<Note> doses = notes.stream()
                .filter(n -> n.isLongActing() && n.getInsulin() != null && n.getInsulin() > 0)
                .sorted(Comparator.comparing(Note::getTimestamp)).toList();
        List<GlycemicEvent> unexplained = unexplainedMoves(userId, oldest);
        InsulinContext insulin = new InsulinContext(insulinPreferences.getRapidIobParameters(userId),
                insulinPreferences.rapidCurveByCode(userId), settings, carbsMapper::toCarbsEntry, zone);
        SickProfile sick = sickProfileService.profile(userId, zone);

        List<Night> nights = new ArrayList<>();
        for (LocalDate date = newest; !date.isBefore(oldest); date = date.minusDays(1)) {
            LocalDateTime notesFrom = date.atTime(NIGHT_START).minusHours(BasalInsulinResolver.LOOKBACK_HOURS);
            LocalDateTime end = date.plusDays(1).atTime(NIGHT_END);
            LocalDateTime evening = date.atTime(EVENING);
            Result result = withoutUnexplained(date, unexplained, BasalNightWindow.cleanSpan(date,
                    notes.stream().filter(n -> !n.getTimestamp().isBefore(notesFrom)
                            && !n.getTimestamp().isAfter(end)).toList(),
                    cgm.stream().filter(p -> !p.at().isBefore(evening) && !p.at().isAfter(end)).toList(),
                    insulin, sick));
            nights.add(new Night(date, result,
                    result.span().flatMap(s -> latestBefore(doses, s.from())).orElse(null)));
        }
        LocalDateTime tonight = newest.plusDays(1).atTime(EVENING);
        boolean lowTonight = cgm.stream()
                .anyMatch(p -> !p.at().isBefore(tonight) && p.mmol() < BasalNightVerdict.LOW_MMOL);
        return new History(nights, lastDoseChange(doses), lowTonight);
    }

    /** Glucose moves the user's log cannot explain, as the twin's calibration leaves them out. */
    private List<GlycemicEvent> unexplainedMoves(UUID userId, LocalDate oldest) {
        if (!toggles.isGlycemicEventDetectionEnabled()) return List.of();
        return eventRepository.findByUserIdAndStateInAndWindowEndAfter(userId,
                        List.of(GlycemicEvent.State.OPEN, GlycemicEvent.State.CONFIRMED), oldest.atTime(EVENING))
                .stream().filter(e -> e.getCategory() != GlycemicEvent.Category.DAWN_PHENOMENON).toList();
    }

    /**
     * Rejects a night with an unexplained move in 18:00-09:00: probably unlogged food or insulin. A
     * falling night is dropped only once the user confirmed it: in doubt, less insulin.
     */
    private static Result withoutUnexplained(LocalDate date, List<GlycemicEvent> unexplained, Result result) {
        if (result.span().isEmpty()) return result;
        LocalDateTime from = date.atTime(EVENING);
        LocalDateTime to = date.plusDays(1).atTime(NIGHT_END);
        boolean rejected = unexplained.stream()
                .filter(e -> e.getWindowStart().isBefore(to) && e.getWindowEnd().isAfter(from))
                .anyMatch(e -> result.verdict() != Verdict.FALLING || e.getState() == GlycemicEvent.State.CONFIRMED);
        if (!rejected) return result;
        Set<Blocker> blockers = EnumSet.of(Blocker.LATE_MEAL_OR_DOSE);
        return new Result(Optional.empty(), Verdict.UNUSABLE, blockers, result.lowSeen());
    }

    private static Optional<Double> latestBefore(List<Note> doses, LocalDateTime at) {
        return doses.stream().filter(d -> !d.getTimestamp().isAfter(at))
                .reduce((earlier, later) -> later).map(Note::getInsulin);
    }

    /**
     * When the latest dose that differs from its predecessor was taken. The predecessor is the dose of
     * the same time a day earlier, so unequal morning and evening doses are no change.
     */
    static LocalDateTime lastDoseChange(List<Note> doses) {
        for (int i = doses.size() - 1; i > 0; i--) {
            Note dose = doses.get(i);
            Note previous = doses.subList(0, i).stream()
                    .filter(d -> minutesFromADayBefore(d, dose) <= 6 * 60)
                    .min(Comparator.comparingLong(d -> minutesFromADayBefore(d, dose)))
                    .orElse(doses.get(i - 1));
            boolean otherInsulin = dose.getInsulinCode() != null && previous.getInsulinCode() != null
                    && !dose.getInsulinCode().equals(previous.getInsulinCode());
            if (otherInsulin || Math.abs(dose.getInsulin() - previous.getInsulin()) > 1e-6) {
                return dose.getTimestamp();
            }
        }
        return null;
    }

    private static long minutesFromADayBefore(Note earlier, Note dose) {
        return Math.abs(Duration.between(earlier.getTimestamp(), dose.getTimestamp()).toMinutes() - 24 * 60);
    }
}
