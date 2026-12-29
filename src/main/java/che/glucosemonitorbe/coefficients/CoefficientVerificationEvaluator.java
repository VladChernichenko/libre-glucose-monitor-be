package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.service.observer.HypoThresholds;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshot;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotRepository;
import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotService;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.HypoEvent;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.HypoEventRepository;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.UserSettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Judges a running coefficient verification: first the hypo guard, then, once it is due, the forecasts
 * since acceptance recomputed with the previous and the accepted set. Settings are never changed here.
 *
 * <p>Deliberately not transactional: the replays take long and the user may cancel the record meanwhile,
 * so the findings are written only by {@link CoefficientVerificationRepository#updateIfRunning}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CoefficientVerificationEvaluator {

    /** This many more hypo episodes since acceptance than in the same time before it asks the user at once. */
    static final long HYPO_EXCESS = 2;
    /**
     * An event this close to the previous one, with no recovery in between, is the same low prompted again:
     * a prompt is repeated 15 min after an answer and ages out after 60.
     */
    static final Duration SAME_EPISODE = Duration.ofMinutes(75);
    /** A verification short of data is extended day by day up to this age. */
    static final int MAX_DAYS = 7;

    private final CoefficientVerificationRepository repository;
    private final HypoEventRepository hypoEventRepository;
    private final ForecastSnapshotRepository snapshotRepository;
    private final ForecastSnapshotService snapshotService;
    private final NoteRepository noteRepository;
    private final GlucoseCalculationsService calculationsService;
    private final UserSettingsService userSettingsService;
    private final UserService userService;

    /**
     * @param v   a RUNNING record; updated in place to what was found, whether or not it could be written
     * @param now server local time, the clock {@code acceptedAt} and hypo events are on
     */
    public void evaluate(CoefficientVerification v, LocalDateTime now) {
        LocalDateTime accepted = v.getAcceptedAt();
        Duration elapsed = Duration.between(accepted, now);
        long before = 0;
        long after = 0;
        for (LocalDateTime start : episodeStarts(v.getUserId(), accepted.minus(elapsed), now)) {
            if (start.isBefore(accepted)) before++;
            else after++;
        }
        v.setHypoBefore((int) before);
        v.setHypoAfter((int) after);

        if (after - before >= HYPO_EXCESS) {
            v.setHypoTriggered(true);
            v.setStatus(Status.AWAITING_DECISION);
        } else if (now.isBefore(v.getVerifiedUntil())) {
            return;
        } else {
            judge(v, now);
        }
        if (repository.updateIfRunning(v) == 0) {
            log.info("Coefficient verification {} stopped running meanwhile; findings dropped", v.getId());
        } else {
            log.info("Coefficient verification {}: status={} verdict={} pairs={} hypos={}/{}",
                    v.getId(), v.getStatus(), v.getVerdict(), v.getComparedPairs(), before, after);
        }
    }

    /**
     * When the hypo episodes starting in {@code [from, to]} began. Events of every state count: a dismissed
     * prompt means no carbs were logged, not that the low was not real. An event continues the previous
     * episode when the event right before it was detected less than {@link #SAME_EPISODE} earlier and had not
     * recovered before this one; so reading that much further back is enough to judge the first event.
     */
    private List<LocalDateTime> episodeStarts(UUID userId, LocalDateTime from, LocalDateTime to) {
        List<LocalDateTime> starts = new ArrayList<>();
        HypoEvent previous = null;
        for (HypoEvent e : hypoEventRepository.findByUserIdAndDetectedAtBetweenOrderByDetectedAtAsc(
                userId, from.minus(SAME_EPISODE), to)) {
            LocalDateTime at = e.getDetectedAt();
            boolean continues = previous != null
                    && at.isBefore(previous.getDetectedAt().plus(SAME_EPISODE))
                    && (recoveredAt(previous) == null || !recoveredAt(previous).isBefore(at));
            if (!continues && !at.isBefore(from)) {
                starts.add(at);
            }
            previous = e;
        }
        return starts;
    }

    /**
     * When the low behind {@code e} ended, if known. An unanswered prompt closed by a recovery reading gets
     * no {@code recoveredAt}; it shows as EXPIRED before the age at which a prompt expires on its own.
     */
    private static LocalDateTime recoveredAt(HypoEvent e) {
        if (e.getRecoveredAt() == null && e.getState() == HypoEvent.State.EXPIRED && e.getResolvedAt() != null
                && e.getResolvedAt().isBefore(e.getDetectedAt().plusMinutes(HypoThresholds.MAX_OPEN_MINUTES))) {
            return e.getResolvedAt();
        }
        return e.getRecoveredAt();
    }

    private void judge(CoefficientVerification v, LocalDateTime now) {
        VerificationVerdict.Result result = VerificationVerdict.of(pairs(v));
        v.setComparedPairs(result.pairs());
        if (result.verdict() == Verdict.NOT_ENOUGH_DATA) {
            LocalDateTime cap = v.getAcceptedAt().plusDays(MAX_DAYS);
            if (v.getVerifiedUntil().isBefore(cap)) {
                LocalDateTime next = v.getVerifiedUntil().plusDays(1);
                v.setVerifiedUntil(next.isAfter(cap) ? cap : next);
                return;
            }
        } else {
            v.setErrorOldMmol(result.errorOld());
            v.setErrorNewMmol(result.errorNew());
        }
        v.setVerdict(result.verdict());
        if (result.verdict() == Verdict.WORSE) {
            v.setStatus(Status.AWAITING_DECISION);
        } else {
            v.setStatus(Status.CLOSED_KEPT);
            v.setClosedAt(now);
        }
    }

    /** One pair per usable forecast snapshot made during the verification. */
    private List<VerificationVerdict.Pair> pairs(CoefficientVerification v) {
        UUID userId = v.getUserId();
        Instant from = instant(v.getAcceptedAt());
        Instant until = instant(v.getVerifiedUntil());
        String username = userService.getUserById(userId).getUsername();
        UserSettingsDTO current = userSettingsService.getUserSettings(userId);
        UserSettingsDTO previous = v.getPrevious().applyTo(current);
        UserSettingsDTO applied = v.getApplied().applyTo(current);

        List<VerificationVerdict.Pair> pairs = new ArrayList<>();
        int failed = 0;
        for (ForecastSnapshot s : snapshotRepository
                .findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(userId, from)) {
            try {
                if (s.getMadeAt().isAfter(until) || s.getStartGlucose() == null || !(s.getStartGlucose() > 0)) {
                    continue;
                }
                LocalDateTime at = snapshotService.wallTime(userId, s.getMadeAt());
                if (!anchorVisible(s, at)) {
                    continue;
                }
                List<PredictionPointDTO> old = calculationsService.replayPath(new ReplayInput(
                        userId, username, at, s.getMadeAt(), s.getStartGlucose(), previous));
                List<PredictionPointDTO> neu = calculationsService.replayPath(new ReplayInput(
                        userId, username, at, s.getMadeAt(), s.getStartGlucose(), applied));
                pairs.add(new VerificationVerdict.Pair(
                        valueAt(old, at, 60), valueAt(neu, at, 60), s.getCheck60Actual(),
                        valueAt(old, at, 120), valueAt(neu, at, 120), s.getCheck120Actual()));
            } catch (RuntimeException e) {
                failed++;
                log.warn("Replay failed for snapshot {} of verification {}: {}",
                        s.getId(), v.getId(), e.getMessage(), e);
            }
        }
        if (failed > 0) {
            log.warn("Verification {}: {} snapshots could not be replayed, {} were", v.getId(), failed, pairs.size());
        }
        return pairs;
    }

    /** A forecast replayed without the note it was made for compares nothing the change affects. */
    private boolean anchorVisible(ForecastSnapshot s, LocalDateTime at) {
        // created_at is on the server clock, timestamp on the user's.
        LocalDateTime knownUntil = LocalDateTime.ofInstant(
                s.getMadeAt().plus(GlucoseCalculationsService.REPLAY_CREATED_AT_SLACK), ZoneId.systemDefault());
        return noteRepository.findByIdAndUserId(s.getNoteId(), s.getUserId())
                .filter((Note n) -> n.getCreatedAt() == null || !n.getCreatedAt().isAfter(knownUntil))
                .filter(n -> n.getTimestamp() == null || !n.getTimestamp().isAfter(at))
                .isPresent();
    }

    /** The forecast {@code minutes} after {@code at}, unrounded where the engine gives it; null if absent. */
    private static Double valueAt(List<PredictionPointDTO> path, LocalDateTime at, int minutes) {
        LocalDateTime time = at.plusMinutes(minutes);
        for (PredictionPointDTO p : path) {
            if (time.equals(p.getTimestamp())) {
                return p.getRawPredictedGlucose() != null ? p.getRawPredictedGlucose() : p.getPredictedGlucose();
            }
        }
        return null;
    }

    /** {@code acceptedAt} and {@code verifiedUntil} are server local time. */
    private static Instant instant(LocalDateTime serverTime) {
        return serverTime.atZone(ZoneId.systemDefault()).toInstant();
    }
}
