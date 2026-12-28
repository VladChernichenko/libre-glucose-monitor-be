package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshot;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotRepository;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotService;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.HypoEvent;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.HypoEventRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.scheduler.CoefficientVerificationScheduler;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.UserSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class CoefficientVerificationEvaluatorTest {

    private static final LocalDateTime ACCEPTED = LocalDateTime.of(2026, 12, 1, 12, 0);
    private static final double OLD_ISF = 2.0;
    private static final double NEW_ISF = 2.4;

    private final UUID userId = UUID.randomUUID();
    private final CoefficientVerificationRepository repository = mock(CoefficientVerificationRepository.class);
    private final HypoEventRepository hypos = mock(HypoEventRepository.class);
    private final ForecastSnapshotRepository snapshots = mock(ForecastSnapshotRepository.class);
    private final ForecastSnapshotService snapshotService = mock(ForecastSnapshotService.class);
    private final NoteRepository notes = mock(NoteRepository.class);
    private final GlucoseCalculationsService calculations = mock(GlucoseCalculationsService.class);
    private final UserSettingsService settingsService = mock(UserSettingsService.class);
    private final UserService userService = mock(UserService.class);

    private final CoefficientVerificationEvaluator evaluator = new CoefficientVerificationEvaluator(
            repository, hypos, snapshots, snapshotService, notes, calculations, settingsService, userService);

    private final List<ForecastSnapshot> stored = new ArrayList<>();

    /** Forecast at +60 and +120: a flat 6.0 with the old ISF, 6.0 + newOffset with the new one. */
    private double newOffset = 2.0;

    @BeforeEach
    void setUp() {
        User user = new User();
        user.setUsername("u");
        when(userService.getUserById(userId)).thenReturn(user);
        when(settingsService.getUserSettings(userId)).thenReturn(new UserSettingsDTO());
        // The user's wall clock is UTC+3, unlike madeAt.
        when(snapshotService.wallTime(eq(userId), any())).thenAnswer(
                i -> LocalDateTime.ofInstant(i.getArgument(1), ZoneOffset.ofHours(3)));
        when(snapshots.findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(eq(userId), any())).thenReturn(stored);
        when(calculations.replayPath(any())).thenAnswer(i -> path(i.getArgument(0)));
        when(repository.updateIfRunning(any())).thenReturn(1);
    }

    private List<PredictionPointDTO> path(ReplayInput in) {
        double value = in.settings().getIsfBreakfast() == NEW_ISF ? 6.0 + newOffset : 6.0;
        return List.of(point(in.at(), 60, value), point(in.at(), 120, value));
    }

    private static PredictionPointDTO point(LocalDateTime at, int minute, double value) {
        return PredictionPointDTO.builder().timestamp(at.plusMinutes(minute)).predictedGlucose(value).build();
    }

    private static CoefficientSet set(double isfBreakfast) {
        return new CoefficientSet(isfBreakfast, null, null, null, null, null, null, null);
    }

    private CoefficientVerification record() {
        return CoefficientVerification.builder()
                .id(UUID.randomUUID()).userId(userId)
                .acceptedAt(ACCEPTED).verifiedUntil(ACCEPTED.plusDays(3))
                .previous(set(OLD_ISF)).applied(set(NEW_ISF))
                .status(Status.RUNNING).build();
    }

    private static Instant instant(LocalDateTime serverTime) {
        return serverTime.atZone(ZoneId.systemDefault()).toInstant();
    }

    /** A snapshot {@code hours} after acceptance, with its anchor note saved at the same moment. */
    private ForecastSnapshot snapshot(int hours) {
        ForecastSnapshot s = new ForecastSnapshot();
        s.setUserId(userId);
        s.setNoteId(UUID.randomUUID());
        s.setMadeAt(instant(ACCEPTED.plusHours(hours)));
        s.setStartGlucose(7.0);
        s.setCheck60Actual(6.0);
        s.setCheck120Actual(6.0);
        Note note = new Note();
        note.setCreatedAt(ACCEPTED.plusHours(hours));
        note.setTimestamp(LocalDateTime.ofInstant(s.getMadeAt(), ZoneOffset.ofHours(3)));
        when(notes.findByIdAndUserId(s.getNoteId(), userId)).thenReturn(Optional.of(note));
        stored.add(s);
        return s;
    }

    private void snapshots(int count) {
        for (int i = 1; i <= count; i++) {
            snapshot(i);
        }
    }

    /** {@code before} hypos in the window before acceptance and {@code after} since it. */
    private void hypos(LocalDateTime now, long before, long after) {
        Duration window = Duration.between(ACCEPTED, now);
        when(hypos.countByUserIdAndStateNotAndDetectedAtBetween(
                userId, HypoEvent.State.DISMISSED, ACCEPTED.minus(window), ACCEPTED)).thenReturn(before);
        when(hypos.countByUserIdAndStateNotAndDetectedAtBetween(
                userId, HypoEvent.State.DISMISSED, ACCEPTED, now)).thenReturn(after);
    }

    @Test
    void twoMoreHyposAsksImmediately() {
        CoefficientVerification v = record();
        LocalDateTime now = ACCEPTED.plusDays(1);
        hypos(now, 1, 3);

        evaluator.evaluate(v, now);

        assertEquals(Status.AWAITING_DECISION, v.getStatus());
        assertTrue(v.isHypoTriggered());
        assertEquals(1, v.getHypoBefore());
        assertEquals(3, v.getHypoAfter());
        assertNull(v.getClosedAt());
        verify(repository).updateIfRunning(v);
        verifyNoInteractions(calculations);
    }

    @Test
    void oneMoreHypoDoesNot() {
        CoefficientVerification v = record();
        LocalDateTime now = ACCEPTED.plusDays(1);
        hypos(now, 1, 2);

        evaluator.evaluate(v, now);

        assertEquals(Status.RUNNING, v.getStatus());
        assertFalse(v.isHypoTriggered());
        verify(repository, never()).updateIfRunning(any());
    }

    /** The count asks for every state but DISMISSED; the query itself is checked in the repository IT. */
    @Test
    void dismissedHyposDoNotCount() {
        LocalDateTime now = ACCEPTED.plusDays(1);

        evaluator.evaluate(record(), now);

        verify(hypos).countByUserIdAndStateNotAndDetectedAtBetween(
                userId, HypoEvent.State.DISMISSED, ACCEPTED, now);
        verify(hypos).countByUserIdAndStateNotAndDetectedAtBetween(
                userId, HypoEvent.State.DISMISSED, ACCEPTED.minusDays(1), ACCEPTED);
    }

    @Test
    void notDueDoesNotReplay() {
        snapshots(10);

        evaluator.evaluate(record(), ACCEPTED.plusDays(3).minusMinutes(1));

        verifyNoInteractions(calculations);
        verify(repository, never()).updateIfRunning(any());
    }

    @Test
    void notEnoughDataExtendsByOneDay() {
        CoefficientVerification v = record();
        snapshots(7);

        evaluator.evaluate(v, ACCEPTED.plusDays(3));

        assertEquals(Status.RUNNING, v.getStatus());
        assertEquals(ACCEPTED.plusDays(4), v.getVerifiedUntil());
        assertEquals(7, v.getComparedPairs());
        assertNull(v.getVerdict());
        assertNull(v.getErrorOldMmol());
        verify(repository).updateIfRunning(v);
    }

    @Test
    void notEnoughDataAtSevenDaysKeeps() {
        CoefficientVerification v = record();
        v.setVerifiedUntil(ACCEPTED.plusDays(7));
        snapshots(7);

        evaluator.evaluate(v, ACCEPTED.plusDays(7));

        assertEquals(Status.CLOSED_KEPT, v.getStatus());
        assertEquals(Verdict.NOT_ENOUGH_DATA, v.getVerdict());
        assertEquals(7, v.getComparedPairs());
        assertNull(v.getErrorOldMmol());
        assertNull(v.getErrorNewMmol());
        assertEquals(ACCEPTED.plusDays(7), v.getClosedAt());
    }

    @Test
    void worseWaitsForTheUser() {
        CoefficientVerification v = record();
        snapshots(8);

        evaluator.evaluate(v, ACCEPTED.plusDays(3));

        assertEquals(Status.AWAITING_DECISION, v.getStatus());
        assertEquals(Verdict.WORSE, v.getVerdict());
        assertFalse(v.isHypoTriggered());
        assertEquals(8, v.getComparedPairs());
        assertEquals(0.0, v.getErrorOldMmol(), 1e-9);
        assertEquals(2.0, v.getErrorNewMmol(), 1e-9);
        assertEquals(0, v.getHypoAfter());
        assertNull(v.getClosedAt());
        verify(settingsService, only()).getUserSettings(userId);
    }

    @Test
    void betterCloses() {
        CoefficientVerification v = record();
        snapshots(8);
        stored.forEach(s -> {
            s.setCheck60Actual(8.0);
            s.setCheck120Actual(8.0);
        });

        evaluator.evaluate(v, ACCEPTED.plusDays(3));

        assertEquals(Status.CLOSED_KEPT, v.getStatus());
        assertEquals(Verdict.BETTER, v.getVerdict());
    }

    @Test
    void replaysAtTheUsersWallTimeAndTheSnapshotsInstant() {
        ForecastSnapshot s = snapshot(1);

        evaluator.evaluate(record(), ACCEPTED.plusDays(3));

        verify(calculations, times(2)).replayPath(argThat(in ->
                in.instant().equals(s.getMadeAt())
                        && in.at().equals(LocalDateTime.ofInstant(s.getMadeAt(), ZoneOffset.ofHours(3)))
                        && in.startGlucose() == 7.0 && in.username().equals("u")));
    }

    @Test
    void rawPredictionIsPreferred() {
        CoefficientVerification v = record();
        snapshots(8);
        doAnswer(i -> {
            List<PredictionPointDTO> path = path(i.getArgument(0));
            path.forEach(p -> p.setRawPredictedGlucose(6.0));
            return path;
        }).when(calculations).replayPath(any());

        evaluator.evaluate(v, ACCEPTED.plusDays(3));

        assertEquals(0, v.getComparedPairs());
    }

    @Test
    void unusableSnapshotsAreNotReplayed() {
        snapshot(1).setStartGlucose(null);
        snapshot(2).setStartGlucose(0.0);
        // Deleted anchor note.
        when(notes.findByIdAndUserId(snapshot(3).getNoteId(), userId)).thenReturn(Optional.empty());
        // Anchor note entered after the forecast was made.
        Note late = new Note();
        late.setCreatedAt(ACCEPTED.plusHours(4).plusSeconds(61));
        when(notes.findByIdAndUserId(snapshot(4).getNoteId(), userId)).thenReturn(Optional.of(late));
        // Anchor note timed after the forecast.
        Note future = new Note();
        future.setCreatedAt(ACCEPTED.plusHours(5));
        ForecastSnapshot s = snapshot(5);
        future.setTimestamp(LocalDateTime.ofInstant(s.getMadeAt(), ZoneOffset.ofHours(3)).plusMinutes(2));
        when(notes.findByIdAndUserId(s.getNoteId(), userId)).thenReturn(Optional.of(future));
        // After the verification window.
        snapshot(73);

        evaluator.evaluate(record(), ACCEPTED.plusDays(3).plusHours(2));

        verifyNoInteractions(calculations);
    }

    @Test
    void failedReplayIsSkippedNotFatal() {
        CoefficientVerification v = record();
        snapshots(9);
        Instant broken = stored.get(0).getMadeAt();
        doAnswer(i -> {
            ReplayInput in = i.getArgument(0);
            if (in.instant().equals(broken)) {
                throw new IllegalStateException("boom");
            }
            return path(in);
        }).when(calculations).replayPath(any());

        evaluator.evaluate(v, ACCEPTED.plusDays(3));

        assertEquals(8, v.getComparedPairs());
        assertEquals(Verdict.WORSE, v.getVerdict());
    }

    @Test
    void sameSetsGiveZeroPairs() {
        CoefficientVerification v = record();
        v.setPrevious(set(NEW_ISF));
        snapshots(10);

        evaluator.evaluate(v, ACCEPTED.plusDays(3));

        assertEquals(0, v.getComparedPairs());
        assertEquals(Status.RUNNING, v.getStatus());
    }

    /** A manual change may cancel the record while the replays run; only the conditional write is allowed. */
    @Test
    void neverSavesTheWholeRecord() {
        snapshots(8);
        when(repository.updateIfRunning(any())).thenReturn(0);

        evaluator.evaluate(record(), ACCEPTED.plusDays(3));

        verify(repository, only()).updateIfRunning(any());
    }

    @Test
    void schedulerContinuesAfterAFailingRecord() {
        CoefficientVerificationEvaluator mocked = mock(CoefficientVerificationEvaluator.class);
        FeatureToggleConfig toggles = mock(FeatureToggleConfig.class);
        when(toggles.isCoefficientVerificationEnabled()).thenReturn(true);
        CoefficientVerification first = record();
        CoefficientVerification second = record();
        when(repository.findByStatus(Status.RUNNING)).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("boom")).when(mocked).evaluate(eq(first), any());

        new CoefficientVerificationScheduler(repository, mocked, toggles).evaluateRunning();

        verify(mocked).evaluate(eq(second), any());
    }

    @Test
    void schedulerDoesNothingWhenSwitchedOff() {
        CoefficientVerificationEvaluator mocked = mock(CoefficientVerificationEvaluator.class);

        new CoefficientVerificationScheduler(repository, mocked, mock(FeatureToggleConfig.class)).evaluateRunning();

        verifyNoInteractions(repository, mocked);
    }
}
