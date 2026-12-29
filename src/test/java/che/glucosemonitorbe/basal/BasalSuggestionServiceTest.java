package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.coefficients.TwinProposalSource;
import che.glucosemonitorbe.coefficients.TwinProposalSource.TwinProposal;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.domain.UserZones;
import che.glucosemonitorbe.dto.BasalSuggestionDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.BasalSuggestionState;
import che.glucosemonitorbe.entity.GlycemicEvent;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.BasalSuggestionStateRepository;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.repository.GlycemicEventRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import che.glucosemonitorbe.service.nutrition.NoteToCarbsEntryMapper;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickProfileService;
import che.glucosemonitorbe.sick.SickSeverity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BasalSuggestionServiceTest {

    /** Four hours off UTC and no clock changes: a UTC mix-up moves every night. */
    private static final ZoneId ZONE = ZoneId.of("Asia/Dubai");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 20);

    private final UUID userId = UUID.randomUUID();
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private final CgmReadingRepository cgmRepository = mock(CgmReadingRepository.class);
    private final NoteRepository noteRepository = mock(NoteRepository.class);
    private final GlycemicEventRepository eventRepository = mock(GlycemicEventRepository.class);
    private final BasalSuggestionStateRepository stateRepository = mock(BasalSuggestionStateRepository.class);
    private final CoefficientVerificationRepository verificationRepository =
            mock(CoefficientVerificationRepository.class);
    private final TwinProposalSource twinSource = mock(TwinProposalSource.class);
    private final SickProfileService sickService = mock(SickProfileService.class);
    private final UserSettingsDTO settings = new UserSettingsDTO();

    private final List<CgmReading> cgm = new ArrayList<>();
    private final List<Note> notes = new ArrayList<>();

    @BeforeEach
    void setUp() {
        toggles.setDigitalTwinEnabled(true);
        toggles.setCoefficientVerificationEnabled(true);
        toggles.setTwinProposalsEnabled(true);
        settings.setTimezone(ZONE.getId());
        when(cgmRepository.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(eq(userId), anyLong(), anyLong()))
                .thenAnswer(i -> cgm.stream().filter(r -> r.getDateTimestamp() >= i.<Long>getArgument(1)
                        && r.getDateTimestamp() <= i.<Long>getArgument(2)).toList());
        when(noteRepository.findByUserIdAndTimestampBetween(eq(userId), any(), any()))
                .thenAnswer(i -> notes.stream().filter(n -> !n.getTimestamp().isBefore(i.getArgument(1))
                        && !n.getTimestamp().isAfter(i.getArgument(2))).toList());
        when(sickService.profile(userId, ZONE)).thenReturn(SickProfile.EMPTY);
        when(stateRepository.findById(userId)).thenReturn(Optional.empty());
        when(twinSource.propose(userId, settings)).thenReturn(Optional.empty());
    }

    private BasalSuggestionService serviceAt(LocalDateTime wallNow) {
        Clock clock = Clock.fixed(wallNow.atZone(ZONE).toInstant(), ZoneOffset.UTC);
        UserSettingsService settingsService = mock(UserSettingsService.class);
        when(settingsService.getUserSettings(userId)).thenReturn(settings);
        UserInsulinPreferencesService insulin = mock(UserInsulinPreferencesService.class);
        when(insulin.getRapidIobParameters(userId)).thenReturn(new RapidInsulinIobParameters(4.0, 55.0));
        BasalNightHistory history = new BasalNightHistory(cgmRepository, noteRepository, eventRepository, insulin,
                sickService, new NoteToCarbsEntryMapper(toggles, new ObjectMapper()), toggles, clock);
        return new BasalSuggestionService(history, settingsService, twinSource, stateRepository,
                verificationRepository, toggles, clock);
    }

    private BasalSuggestionService service() {
        return serviceAt(TODAY.atTime(10, 0));
    }

    private BasalSuggestionDTO get() {
        return service().getSuggestion(userId);
    }

    private void workingTwin() {
        when(twinSource.propose(userId, settings)).thenReturn(Optional.of(
                Map.of(MealWindow.LUNCH, new TwinProposal(2.2, null, null, 3, 0))));
    }

    /** {@code nightsAgo} 1 is the night that ended this morning. */
    private static LocalDate evening(int nightsAgo) {
        return TODAY.minusDays(nightsAgo);
    }

    /** Sensor data 18:00-09:00: {@code start} until 22:00, then a straight line to {@code end}. */
    private void night(int nightsAgo, double start, double end) {
        LocalDateTime ten = evening(nightsAgo).atTime(22, 0);
        for (int m = -240; m <= 660; m += 5) {
            reading(ten.plusMinutes(m), start + (end - start) * Math.max(0, m) / 660.0);
        }
    }

    private void reading(LocalDateTime at, double mmol) {
        long ms = UserZones.toEpochMs(at, ZONE);
        cgm.removeIf(r -> r.getDateTimestamp() == ms);
        CgmReading r = new CgmReading();
        r.setUserId(userId);
        r.setDateTimestamp(ms);
        r.setSgv((int) Math.round(mmol * 18.018));
        cgm.add(r);
    }

    private void low(LocalDateTime at) {
        for (int m = -30; m <= 30; m += 5) reading(at.plusMinutes(m), m == 0 ? 3.5 : 3.7);
    }

    private void rising(int... nightsAgo) {
        for (int n : nightsAgo) night(n, 6, 10);
    }

    private void falling(int... nightsAgo) {
        for (int n : nightsAgo) night(n, 10, 6);
    }

    private void flat(int... nightsAgo) {
        for (int n : nightsAgo) night(n, 6, 6);
    }

    private void dose(LocalDateTime at, double units) {
        note(at, 0, units, Note.TYPE_LONG_ACTING);
    }

    private Note note(LocalDateTime at, double carbs, double units, String type) {
        Note n = new Note(userId, at, carbs, units, "m");
        n.setType(type);
        notes.add(n);
        return n;
    }

    /** One dose every evening at 21:00, from {@code from} to {@code to} nights ago. */
    private void doses(double units, int from, int to) {
        for (int n = from; n >= to; n--) dose(evening(n).atTime(21, 0), units);
    }

    private void doses(double units) {
        doses(units, 20, 1);
    }

    @Test
    void threeRisingNightsProposePlus10Percent() {
        doses(20);
        rising(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.show()).isTrue();
        assertThat(dto.stage()).isEqualTo("BASAL");
        assertThat(dto.cleanNights()).isEqualTo(3);
        assertThat(dto.verdict()).isEqualTo("RISING");
        assertThat(dto.currentUnits()).isEqualTo(20);
        assertThat(dto.proposedUnits()).isEqualTo(22);
        assertThat(dto.blockers()).isEmpty();
        assertThat(dto.nights()).extracting(BasalSuggestionDTO.Night::date)
                .containsExactly(evening(1), evening(2), evening(3));
        assertThat(dto.nights().getFirst())
                .isEqualTo(new BasalSuggestionDTO.Night(evening(1), "RISING", 6.0, 10.0, 11.0));
    }

    @Test
    void threeFallingProposeMinus() {
        doses(20);
        falling(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.verdict()).isEqualTo("FALLING");
        assertThat(dto.proposedUnits()).isEqualTo(18);
    }

    @Test
    void smallDoseMovesAtLeast1U() {
        doses(6);
        rising(1, 2, 3);

        assertThat(get().proposedUnits()).isEqualTo(7);
    }

    @Test
    void smallDoseFallsBy1U() {
        doses(4);
        falling(1, 2, 3);

        assertThat(get().proposedUnits()).isEqualTo(3);
    }

    @Test
    void neverBelow1U() {
        doses(1);
        falling(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.verdict()).isEqualTo("FALLING");
        assertThat(dto.proposedUnits()).isNull();
    }

    @Test
    void halfUnitDosesEndOnWholeUnits() {
        assertThat(BasalSuggestionService.step(7.5, true)).isEqualTo(8);
        assertThat(BasalSuggestionService.step(7.5, false)).isEqualTo(6);
        assertThat(BasalSuggestionService.step(1.5, true)).isEqualTo(2);
        assertThat(BasalSuggestionService.step(1.5, false)).isEqualTo(1);
        assertThat(BasalSuggestionService.step(0.5, false)).isNull();
    }

    @Test
    void mixedNightsShowNothing() {
        workingTwin();
        doses(20);
        rising(1, 3);
        flat(2);

        BasalSuggestionDTO dto = get();

        assertThat(dto.show()).isFalse();
        assertThat(dto.verdict()).isNull();
        assertThat(dto.proposedUnits()).isNull();
        assertThat(dto.cleanNights()).isEqualTo(1);
        assertThat(dto.nights()).hasSize(3);
    }

    @Test
    void noLoggedDoseShowsNothing() {
        workingTwin();
        rising(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.show()).isFalse();
        assertThat(dto.currentUnits()).isNull();
        assertThat(dto.proposedUnits()).isNull();
    }

    @Test
    void missingDoseIsReportedAsBlocker() {
        rising(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.show()).isTrue();
        assertThat(dto.stage()).isEqualTo("BASAL");
        assertThat(dto.blockers()).containsExactly("no_basal_dose");
    }

    @Test
    void doseChangeDropsEarlierNights() {
        doses(20, 20, 3);
        doses(22, 2, 1);
        rising(1, 2, 3, 4, 5);

        BasalSuggestionDTO dto = get();

        assertThat(dto.cleanNights()).isEqualTo(2);
        assertThat(dto.currentUnits()).isEqualTo(22);
        assertThat(dto.verdict()).isNull();
        assertThat(dto.proposedUnits()).isNull();
    }

    @Test
    void aDoseChangedAfterTheLastNightDropsThemAll() {
        for (int n = 20; n >= 1; n--) dose(evening(n).atTime(9, 30), 20);
        dose(TODAY.atTime(9, 30), 22);
        rising(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.cleanNights()).isZero();
        assertThat(dto.proposedUnits()).isNull();
    }

    @Test
    void unequalMorningAndEveningDosesAreNoChange() {
        for (int n = 20; n >= 1; n--) {
            dose(evening(n).atTime(8, 0), 12);
            dose(evening(n).atTime(21, 0), 8);
        }
        dose(TODAY.atTime(8, 0), 12);
        rising(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.currentUnits()).isEqualTo(8);
        assertThat(dto.proposedUnits()).isEqualTo(9);
    }

    @Test
    void unusableNightsAreSkippedWithoutBreakingTheRun() {
        doses(20);
        rising(1, 3, 5);
        rising(2);
        note(evening(2).plusDays(1).atTime(2, 0), 40, 0, Note.TYPE_NORMAL);

        BasalSuggestionDTO dto = get();

        assertThat(dto.proposedUnits()).isEqualTo(22);
        assertThat(dto.nights()).extracting(BasalSuggestionDTO.Night::date)
                .containsExactly(evening(1), evening(3), evening(5));
    }

    @Test
    void nightsOlderThan14DaysDoNotCount() {
        doses(20, 24, 1);
        rising(1, 2, 15);

        assertThat(get().cleanNights()).isEqualTo(2);
    }

    @Test
    void aNightCountsOnlyAfter9() {
        doses(20);
        rising(1, 2, 3);

        assertThat(serviceAt(TODAY.atTime(8, 59)).getSuggestion(userId).cleanNights()).isEqualTo(2);
        assertThat(serviceAt(TODAY.atTime(9, 0)).getSuggestion(userId).cleanNights()).isEqualTo(3);
    }

    @Test
    void aLowOnARejectedNightWithholdsTheIncrease() {
        doses(20);
        rising(1, 2, 3, 6);
        note(evening(6).plusDays(1).atTime(2, 0), 15, 0, Note.TYPE_HYPO_TREATMENT);
        low(evening(6).plusDays(1).atTime(2, 0));

        BasalSuggestionDTO dto = get();

        assertThat(dto.verdict()).isEqualTo("RISING");
        assertThat(dto.proposedUnits()).isNull();
        assertThat(service().holdsBackCoefficients(userId)).isTrue();
    }

    @Test
    void aLowOnAnEarlierDoseWithholdsTheIncreaseToo() {
        doses(20, 20, 5);
        doses(18, 4, 1);
        rising(1, 2, 3);
        night(14, 6, 6);
        low(evening(14).plusDays(1).atTime(2, 0));

        assertThat(get().verdict()).isEqualTo("RISING");
        assertThat(get().proposedUnits()).isNull();
    }

    @Test
    void aTreatedHypoWithoutASensorLowWithholdsTheIncrease() {
        doses(20);
        rising(1, 2, 3);
        note(evening(6).plusDays(1).atTime(2, 0), 15, 0, Note.TYPE_HYPO_TREATMENT);

        assertThat(get().verdict()).isEqualTo("RISING");
        assertThat(get().proposedUnits()).isNull();
    }

    @Test
    void aTreatedHypoTonightWithholdsTheIncrease() {
        doses(20);
        rising(2, 3, 4);
        note(TODAY.atTime(3, 0), 15, 0, Note.TYPE_HYPO_TREATMENT);

        BasalSuggestionDTO dto = serviceAt(TODAY.atTime(7, 0)).getSuggestion(userId);

        assertThat(dto.verdict()).isEqualTo("RISING");
        assertThat(dto.proposedUnits()).isNull();
    }

    @Test
    void aLowTypedIntoANoteWithholdsTheIncrease() {
        doses(20);
        rising(1, 2, 3);
        Note note = note(evening(5).atTime(18, 0), 0, 0, Note.TYPE_NORMAL);
        note.setGlucoseLevel(3.8);
        assertThat(get().proposedUnits()).isNull();

        note.setGlucoseLevel(3.9);
        assertThat(get().proposedUnits()).isEqualTo(22);
        note.setGlucoseLevel(0.0); // not measured
        assertThat(get().proposedUnits()).isEqualTo(22);
    }

    @Test
    void aDaytimeLowDoesNotWithholdTheIncrease() {
        doses(20);
        rising(1, 2, 3);
        note(evening(2).atTime(15, 0), 15, 0, Note.TYPE_HYPO_TREATMENT);

        assertThat(get().proposedUnits()).isEqualTo(22);
    }

    @Test
    void aLowTheArtifactFilterDropsStillWithholdsTheIncrease() {
        doses(20);
        rising(1, 2, 3);
        reading(evening(2).atTime(20, 0), 3.0); // 6.0 -> 3.0 -> 6.0 within 10 minutes

        assertThat(get().verdict()).isEqualTo("RISING");
        assertThat(get().proposedUnits()).isNull();
    }

    @Test
    void aDoseWithoutACounterpartTheDayBeforeIsADoseChange() {
        doses(20, 20, 1);
        for (int n = 2; n >= 1; n--) dose(evening(n).atTime(8, 0), 20); // a second daily dose, same amount
        rising(1, 2, 3, 4);

        assertThat(get().cleanNights()).isEqualTo(2);
        assertThat(get().proposedUnits()).isNull();
    }

    @Test
    void theFirstLoggedDoseIsNoChangeWhereTheLogStarts() {
        doses(20, 3, 1);
        rising(1, 2, 3);

        assertThat(get().cleanNights()).isEqualTo(3);
    }

    @Test
    void aSplitInjectionGivesNoUnits() {
        for (int n = 20; n >= 1; n--) {
            dose(evening(n).atTime(20, 50 + n % 3), 12);
            dose(evening(n).atTime(20, 55 + n % 3), 8);
        }
        rising(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.verdict()).isEqualTo("RISING");
        assertThat(dto.currentUnits()).isNull();
        assertThat(dto.proposedUnits()).isNull();
        assertThatThrownBy(() -> service().accept(userId)).hasMessageContaining("split");
        verify(stateRepository, never()).save(any());
    }

    @Test
    void acceptSaysWhyItIsRefused() {
        assertThatThrownBy(() -> service().accept(userId)).hasMessageContaining("nights");

        doses(1);
        falling(1, 2, 3);
        assertThatThrownBy(() -> service().accept(userId)).hasMessageContaining("lowest");

        rising(1, 2, 3);
        low(evening(5).atTime(23, 0));
        assertThatThrownBy(() -> service().accept(userId)).hasMessageContaining("low glucose");

        acted(LocalDateTime.of(2026, 12, 20, 5, 0));
        assertThatThrownBy(() -> service().accept(userId)).hasMessageContaining("already answered");
    }

    @Test
    void aLowInTheNightStillRunningWithholdsTheIncrease() {
        doses(20);
        rising(2, 3, 4);
        low(TODAY.atTime(3, 0));

        assertThat(serviceAt(TODAY.atTime(7, 0)).getSuggestion(userId).verdict()).isEqualTo("RISING");
        assertThat(serviceAt(TODAY.atTime(7, 0)).getSuggestion(userId).proposedUnits()).isNull();
    }

    @Test
    void aLowDoesNotWithholdADecrease() {
        doses(20);
        falling(1, 2, 3);
        low(evening(2).plusDays(1).atTime(2, 0));

        assertThat(get().proposedUnits()).isEqualTo(18);
    }

    @Test
    void sickNightsAreReported() {
        doses(20);
        rising(1, 2, 3);
        when(sickService.profile(userId, ZONE)).thenReturn(new SickProfile(List.of(new SickProfile.Span(
                evening(1).atTime(12, 0), TODAY.atTime(8, 0), TODAY.atTime(8, 0), SickSeverity.values()[0])), null));

        BasalSuggestionDTO dto = get();

        assertThat(dto.cleanNights()).isEqualTo(2);
        assertThat(dto.blockers()).containsExactly("sick");
    }

    @Test
    void aClockChangeNightIsSkippedWithoutABlocker() {
        settings.setTimezone("Europe/Berlin");
        ZoneId berlin = ZoneId.of("Europe/Berlin");
        when(sickService.profile(userId, berlin)).thenReturn(SickProfile.EMPTY);
        LocalDate change = LocalDate.of(2026, 10, 24); // clocks go back on the 25th
        dose(change.minusDays(1).atTime(21, 0), 20);
        dose(change.atTime(21, 0), 20);
        for (long ms = change.atTime(18, 0).atZone(berlin).toInstant().toEpochMilli();
             ms <= change.plusDays(1).atTime(9, 0).atZone(berlin).toInstant().toEpochMilli(); ms += 300_000) {
            CgmReading r = new CgmReading();
            r.setDateTimestamp(ms);
            r.setSgv(108);
            cgm.add(r);
        }
        LocalDateTime inDubai = LocalDateTime.ofInstant(
                change.plusDays(1).atTime(10, 0).atZone(berlin).toInstant(), ZONE);

        BasalSuggestionDTO dto = serviceAt(inDubai).getSuggestion(userId);

        assertThat(dto.cleanNights()).isZero();
        assertThat(dto.nights()).isEmpty();
    }

    private void flag(int nightsAgo, GlycemicEvent.Category category, GlycemicEvent.State state) {
        toggles.setGlycemicEventDetectionEnabled(true);
        when(eventRepository.findByUserIdAndStateInAndWindowEndAfter(eq(userId), any(), any()))
                .thenReturn(List.of(GlycemicEvent.builder().userId(userId).category(category).state(state)
                        .windowStart(evening(nightsAgo).atTime(19, 0)).windowEnd(evening(nightsAgo).atTime(23, 0))
                        .build()));
    }

    @Test
    void aNightWithAnUnexplainedMoveDoesNotArgueForMore() {
        doses(20);
        rising(1, 2, 3);
        flag(2, GlycemicEvent.Category.UNLOGGED_FOOD, GlycemicEvent.State.OPEN);

        BasalSuggestionDTO dto = get();

        assertThat(dto.cleanNights()).isEqualTo(2);
        assertThat(dto.blockers()).containsExactly("late_meal_or_dose");
    }

    @Test
    void dawnRiseIsNotAnUnexplainedMove() {
        doses(20);
        rising(1, 2, 3);
        flag(2, GlycemicEvent.Category.DAWN_PHENOMENON, GlycemicEvent.State.OPEN);

        assertThat(get().cleanNights()).isEqualTo(3);
    }

    @Test
    void onlyAConfirmedFlagDropsAFallingNight() {
        doses(20);
        falling(1, 2, 3);
        flag(2, GlycemicEvent.Category.UNLOGGED_INSULIN, GlycemicEvent.State.OPEN);
        assertThat(get().proposedUnits()).isEqualTo(18);

        flag(2, GlycemicEvent.Category.UNLOGGED_INSULIN, GlycemicEvent.State.CONFIRMED);
        assertThat(get().cleanNights()).isEqualTo(2);
    }

    @Test
    void threeDayCooldownAfterAction() {
        doses(20);
        rising(1, 2, 3);
        LocalDateTime nowUtc = LocalDateTime.ofInstant(
                TODAY.atTime(10, 0).atZone(ZONE).toInstant(), ZoneOffset.UTC);
        acted(nowUtc.minusDays(3).plusMinutes(1));

        assertThat(get().show()).isFalse();
        assertThat(get().verdict()).isEqualTo("RISING");
        assertThat(get().proposedUnits()).isNull();
        assertThat(service().holdsBackCoefficients(userId)).isTrue();
        assertThatThrownBy(() -> service().accept(userId)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service().dismiss(userId)).isInstanceOf(IllegalStateException.class);
        verify(stateRepository, never()).save(any());

        acted(nowUtc.minusDays(3));
        assertThat(get().show()).isTrue();
    }

    private void acted(LocalDateTime at) {
        acted(at, null);
    }

    private void acted(LocalDateTime at, LocalDate answeredNight) {
        when(stateRepository.findById(userId))
                .thenReturn(Optional.of(new BasalSuggestionState(userId, at, answeredNight)));
    }

    /** The advice from nights 4-6 was answered on the morning after them, over 3 days ago. */
    private void answeredThreeNightsAgo() {
        doses(20);
        rising(4, 5, 6);
        acted(TODAY.minusDays(3).atTime(5, 0), evening(4));
    }

    @Test
    void answeredNightsDoNotAdviseAgain() {
        answeredThreeNightsAgo();

        BasalSuggestionDTO dto = get();

        assertThat(dto.proposedUnits()).isNull();
        assertThat(dto.verdict()).isNull();
        assertThat(dto.cleanNights()).isZero();
        assertThat(dto.nights()).isEmpty();
        assertThatThrownBy(() -> service().accept(userId)).hasMessageContaining("nights");
    }

    @Test
    void answeredNightsStillHoldTheCoefficientsBack() {
        workingTwin();
        answeredThreeNightsAgo();

        assertThat(service().holdsBackCoefficients(userId)).isTrue();
        assertThat(get().stage()).isEqualTo("BASAL");
    }

    @Test
    void aNewAdviceNeedsThreeNightsAfterTheAnswer() {
        answeredThreeNightsAgo();
        rising(1, 2);
        assertThat(get().cleanNights()).isEqualTo(2);
        assertThat(get().proposedUnits()).isNull();

        rising(3);
        assertThat(get().proposedUnits()).isEqualTo(22);
    }

    @Test
    void anAnswerRecordsTheNewestCountedNight() {
        doses(20);
        rising(2, 3, 4);
        service().accept(userId);

        ArgumentCaptor<BasalSuggestionState> saved = ArgumentCaptor.forClass(BasalSuggestionState.class);
        verify(stateRepository).save(saved.capture());
        assertThat(saved.getValue().getAnsweredNight()).isEqualTo(evening(2));
    }

    @Test
    void dismissingProgressKeepsTheNightsAlreadyAnswered() {
        answeredThreeNightsAgo();
        rising(1);
        service().dismiss(userId);

        ArgumentCaptor<BasalSuggestionState> saved = ArgumentCaptor.forClass(BasalSuggestionState.class);
        verify(stateRepository).save(saved.capture());
        assertThat(saved.getValue().getAnsweredNight()).isEqualTo(evening(4));
    }

    private void openVerification(Status status) {
        when(verificationRepository.findFirstByUserIdAndStatusIn(userId,
                List.of(Status.RUNNING, Status.AWAITING_DECISION)))
                .thenReturn(Optional.of(CoefficientVerification.builder().userId(userId).status(status).build()));
    }

    @Test
    void anOpenVerificationDoesNotSendTheUserBackToBasal() {
        when(twinSource.propose(userId, settings)).thenReturn(Optional.of(Map.of()));
        openVerification(Status.RUNNING);

        assertThat(get().stage()).isEqualTo("COEFFICIENTS");
        assertThat(get().show()).isFalse();
        assertThat(service().holdsBackCoefficients(userId)).isFalse();
    }

    @Test
    void scalesJustResetDoNotSendTheUserBackToBasal() {
        when(twinSource.propose(userId, settings)).thenReturn(Optional.of(Map.of()));
        when(twinSource.isAwaitingRefit(userId)).thenReturn(true);

        assertThat(get().stage()).isEqualTo("COEFFICIENTS");
        assertThat(get().show()).isFalse();
    }

    @Test
    void aWrongBasalHoldsBackDuringAVerificationAndAfterAReset() {
        openVerification(Status.AWAITING_DECISION);
        when(twinSource.isAwaitingRefit(userId)).thenReturn(true);
        doses(20);

        rising(1, 2, 3);
        assertThat(get().stage()).isEqualTo("BASAL");
        assertThat(service().holdsBackCoefficients(userId)).isTrue();

        falling(1, 2, 3);
        assertThat(get().show()).isTrue();
        assertThat(service().holdsBackCoefficients(userId)).isTrue();
    }

    @Test
    void acceptAndDismissRecordTheTime() {
        doses(20);
        rising(1, 2, 3);

        service().accept(userId);
        service().dismiss(userId);

        ArgumentCaptor<BasalSuggestionState> saved = ArgumentCaptor.forClass(BasalSuggestionState.class);
        verify(stateRepository, org.mockito.Mockito.times(2)).save(saved.capture());
        assertThat(saved.getAllValues()).allSatisfy(s -> {
            assertThat(s.getUserId()).isEqualTo(userId);
            assertThat(s.getLastActionAt()).isEqualTo(LocalDateTime.ofInstant(
                    Instant.parse("2026-12-20T06:00:00Z"), ZoneOffset.UTC));
        });
    }

    @Test
    void progressWithoutAProposalCanBeDismissedButNotAccepted() {
        assertThatThrownBy(() -> service().accept(userId)).isInstanceOf(IllegalStateException.class);
        service().dismiss(userId);
        verify(stateRepository).save(any());
    }

    @Test
    void newUserStartsInBasalStage() {
        BasalSuggestionDTO dto = get();

        assertThat(dto.stage()).isEqualTo("BASAL");
        assertThat(dto.cleanNights()).isZero();
        assertThat(dto.show()).isTrue();
        assertThat(dto.verdict()).isNull();
        assertThat(dto.nights()).isEmpty();
        assertThat(dto.blockers()).containsExactly("sensor_gap", "no_basal_dose");
        assertThat(service().holdsBackCoefficients(userId)).isTrue();
    }

    @Test
    void aTwinWithNothingToProposeKeepsTheBasalStage() {
        when(twinSource.propose(userId, settings)).thenReturn(Optional.of(Map.of()));

        assertThat(get().stage()).isEqualTo("BASAL");
    }

    @Test
    void threeFlatNightsEndBasalStage() {
        doses(20);
        flat(1, 2, 3);

        BasalSuggestionDTO dto = get();

        assertThat(dto.stage()).isEqualTo("COEFFICIENTS");
        assertThat(dto.show()).isFalse();
        assertThat(dto.verdict()).isEqualTo("FLAT");
        assertThat(dto.proposedUnits()).isNull();
        assertThat(service().holdsBackCoefficients(userId)).isFalse();
    }

    @Test
    void workingTwinWithUnknownBasalDoesNotSuppress() {
        workingTwin();

        assertThat(get().stage()).isEqualTo("COEFFICIENTS");
        assertThat(get().show()).isFalse();
        assertThat(service().holdsBackCoefficients(userId)).isFalse();
    }

    @Test
    void workingTwinWaitsWhileBasalIsWrong() {
        workingTwin();
        doses(20);
        rising(1, 2, 3);

        assertThat(get().show()).isTrue();
        assertThat(get().stage()).isEqualTo("BASAL");
        assertThat(service().holdsBackCoefficients(userId)).isTrue();
    }

    @Test
    void flagOffHoldsNothingBack() {
        toggles.setTwinProposalsEnabled(false);

        assertThat(service().holdsBackCoefficients(userId)).isFalse();
        verify(noteRepository, never()).findByUserIdAndTimestampBetween(any(), any(), any());
    }
}
