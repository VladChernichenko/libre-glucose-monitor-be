package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.basal.BasalNightVerdict.Point;
import che.glucosemonitorbe.basal.BasalNightVerdict.Verdict;
import che.glucosemonitorbe.basal.BasalNightWindow.Blocker;
import che.glucosemonitorbe.basal.BasalNightWindow.InsulinContext;
import che.glucosemonitorbe.basal.BasalNightWindow.Result;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickSeverity;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.DoubleUnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

class BasalNightWindowTest {

    private static final LocalDate NIGHT = LocalDate.of(2026, 12, 1);
    private static final LocalDateTime TEN_PM = NIGHT.atTime(22, 0);
    private static final LocalDateTime NINE_AM = NIGHT.plusDays(1).atTime(9, 0);
    private static final InsulinContext INSULIN =
            new InsulinContext(new RapidInsulinIobParameters(4.0, 55.0), null, new UserSettingsDTO());

    private static Note note(LocalDateTime at, double carbs, double insulin, String type) {
        Note n = new Note(UUID.randomUUID(), at, carbs, insulin, "m");
        n.setType(type);
        return n;
    }

    private static Note longActing() {
        return note(NIGHT.atTime(21, 0), 0, 20, Note.TYPE_LONG_ACTING);
    }

    private static List<Note> notes(Note... extra) {
        List<Note> notes = new ArrayList<>(List.of(extra));
        notes.add(longActing());
        return notes;
    }

    /** Readings every 5 minutes from 22:00 to 09:00; {@code mmol} takes minutes since 22:00. */
    private static List<Point> cgm(DoubleUnaryOperator mmol) {
        List<Point> points = new ArrayList<>();
        for (int m = 0; m <= 11 * 60; m += 5) {
            points.add(new Point(TEN_PM.plusMinutes(m), mmol.applyAsDouble(m)));
        }
        return points;
    }

    private static List<Point> flat() {
        return cgm(m -> 6.0);
    }

    private static List<Point> without(List<Point> points, LocalDateTime from, LocalDateTime to) {
        return points.stream().filter(p -> p.at().isBefore(from) || p.at().isAfter(to)).toList();
    }

    private static Result run(List<Note> notes, List<Point> cgm, SickProfile sick) {
        return BasalNightWindow.cleanSpan(NIGHT, notes, cgm, INSULIN, sick);
    }

    private static Result run(List<Note> notes, List<Point> cgm) {
        return run(notes, cgm, SickProfile.EMPTY);
    }

    private static void rejected(Result r, Blocker... blockers) {
        assertThat(r.span()).isEmpty();
        assertThat(r.verdict()).isEqualTo(Verdict.UNUSABLE);
        assertThat(r.blockers()).containsExactly(blockers);
    }

    @Test
    void quietNightGivesTheWholeWindow() {
        Result r = run(notes(), flat());

        assertThat(r.blockers()).isEmpty();
        assertThat(r.verdict()).isEqualTo(Verdict.FLAT);
        assertThat(r.lowSeen()).isFalse();
        BasalNightWindow.Span span = r.span().orElseThrow();
        assertThat(span.from()).isEqualTo(TEN_PM);
        assertThat(span.to()).isEqualTo(NINE_AM);
        assertThat(span.hours()).isEqualTo(11.0);
        assertThat(span.startMmol()).isEqualTo(6.0);
        assertThat(span.endMmol()).isEqualTo(6.0);
    }

    @Test
    void lateMealShortensTheSpan() {
        Result r = run(notes(note(NIGHT.atTime(21, 0), 40, 0, Note.TYPE_NORMAL)), flat());

        BasalNightWindow.Span span = r.span().orElseThrow();
        assertThat(span.from()).isAfter(TEN_PM.plusHours(1));
        assertThat(span.to()).isEqualTo(NINE_AM);
    }

    @Test
    void spanUnder5hIsEmpty() {
        rejected(run(notes(note(NIGHT.plusDays(1).atTime(2, 0), 40, 0, Note.TYPE_NORMAL)), flat()),
                Blocker.LATE_MEAL_OR_DOSE);
    }

    @Test
    void correctionDoseShortensTheSpan() {
        Result r = run(notes(note(NIGHT.plusDays(1).atTime(4, 0), 0, 2, Note.TYPE_NORMAL)), flat());

        BasalNightWindow.Span span = r.span().orElseThrow();
        assertThat(span.from()).isEqualTo(TEN_PM);
        assertThat(span.to()).isEqualTo(NIGHT.plusDays(1).atTime(3, 55));
    }

    @Test
    void longActingDoseIsNotInsulinOnBoard() {
        Result r = run(List.of(note(NIGHT.plusDays(1).atTime(1, 0), 0, 20, Note.TYPE_LONG_ACTING)), flat());

        assertThat(r.span().orElseThrow().hours()).isEqualTo(11.0);
    }

    @Test
    void doseUsesItsOwnCurve() {
        InsulinContext slow = new InsulinContext(INSULIN.rapid(),
                code -> new RapidInsulinIobParameters(10.0, 150.0), new UserSettingsDTO());
        Note dose = note(NIGHT.atTime(21, 0), 0, 20, Note.TYPE_NORMAL);
        dose.setInsulinCode("SLOW");

        Result r = BasalNightWindow.cleanSpan(NIGHT, notes(dose), flat(), slow, SickProfile.EMPTY);

        rejected(r, Blocker.LATE_MEAL_OR_DOSE);
        assertThat(run(notes(dose), flat()).span()).isPresent();
    }

    @Test
    void activityFromTheEveningExcludes() {
        Note run = note(NIGHT.atTime(19, 0), 0, 0, Note.TYPE_ACTIVITY);
        run.setDurationMin(45);

        rejected(run(notes(run), flat()), Blocker.ACTIVITY);
    }

    @Test
    void morningActivityBeforeThatEveningDoesNotExclude() {
        Note run = note(NIGHT.atTime(8, 0), 0, 0, Note.TYPE_ACTIVITY);
        run.setDurationMin(45);

        assertThat(run(notes(run), flat()).blockers()).isEmpty();
    }

    @Test
    void hypoTreatmentExcludes() {
        Note gel = note(NIGHT.plusDays(1).atTime(3, 0), 15, 0, Note.TYPE_HYPO_TREATMENT);

        rejected(run(notes(gel), flat()), Blocker.LATE_MEAL_OR_DOSE);
    }

    @Test
    void sickNightExcludes() {
        SickProfile sick = new SickProfile(List.of(new SickProfile.Span(
                NIGHT.atTime(12, 0), null, NIGHT.atTime(12, 0), SickSeverity.values()[0])), null);

        rejected(run(notes(), flat(), sick), Blocker.SICK);
    }

    @Test
    void noLongActingDoseExcludes() {
        rejected(run(List.of(), flat()), Blocker.NO_BASAL_DOSE);
    }

    @Test
    void morningDoseOfThatDayCounts() {
        assertThat(run(List.of(note(NIGHT.atTime(8, 0), 0, 20, Note.TYPE_LONG_ACTING)), flat()).blockers())
                .isEmpty();
    }

    @Test
    void sensorGapSplitsTheSpanAndTheLongerPartCounts() {
        Result r = run(notes(), without(flat(), NIGHT.atTime(23, 0), NIGHT.atTime(23, 30)));

        assertThat(r.span().orElseThrow().from()).isEqualTo(NIGHT.atTime(23, 35));
        assertThat(r.span().orElseThrow().to()).isEqualTo(NINE_AM);
    }

    @Test
    void sensorGapThatLeavesNo5hRejects() {
        rejected(run(notes(), without(flat(), NIGHT.plusDays(1).atTime(2, 0), NIGHT.plusDays(1).atTime(4, 30))),
                Blocker.SENSOR_GAP);
    }

    @Test
    void noReadingsIsASensorGap() {
        rejected(run(notes(), List.of()), Blocker.SENSOR_GAP);
    }

    @Test
    void lowInATornSpanIsFallingNotRising() {
        List<Point> torn = without(cgm(m -> m == 60 ? 3.5 : 4.5 + m / 100.0),
                NIGHT.plusDays(1).atTime(2, 0), NIGHT.plusDays(1).atTime(4, 30));

        Result r = run(notes(), torn);

        assertThat(r.verdict()).isEqualTo(Verdict.FALLING);
        assertThat(r.blockers()).isEmpty();
        assertThat(r.lowSeen()).isTrue();
        assertThat(r.span()).isPresent();
    }

    @Test
    void lowOutsideTheSpanNeverCountsAsRising() {
        Note dose = note(NIGHT.atTime(21, 0), 0, 3, Note.TYPE_NORMAL);
        Result r = run(notes(dose), cgm(m -> m == 30 ? 3.5 : 4.5 + m / 100.0));

        assertThat(r.span().orElseThrow().from()).isAfter(TEN_PM.plusMinutes(30));
        assertThat(r.verdict()).isEqualTo(Verdict.UNUSABLE);
        assertThat(r.lowSeen()).isTrue();
    }

    @Test
    void lowIsReportedOnARejectedNight() {
        Note gel = note(NIGHT.plusDays(1).atTime(3, 0), 15, 0, Note.TYPE_HYPO_TREATMENT);

        assertThat(run(notes(gel), cgm(m -> m == 295 ? 3.2 : 6.0)).lowSeen()).isTrue();
    }

    @Test
    void blockerCodesAreTheApiOnes() {
        assertThat(Blocker.values()).extracting(Blocker::code).containsExactly(
                "late_meal_or_dose", "activity", "sensor_gap", "sick", "no_basal_dose");
    }
}
