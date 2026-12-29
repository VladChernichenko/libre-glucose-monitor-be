package che.glucosemonitorbe.basal;

import che.glucosemonitorbe.basal.BasalNightHistory.History;
import che.glucosemonitorbe.basal.BasalNightHistory.Night;
import che.glucosemonitorbe.basal.BasalNightVerdict.Verdict;
import che.glucosemonitorbe.basal.BasalNightWindow.Blocker;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.coefficients.TwinProposalSource;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.BasalSuggestionDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.BasalSuggestionState;
import che.glucosemonitorbe.repository.BasalSuggestionStateRepository;
import che.glucosemonitorbe.service.UserSettingsService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Advice on the long-acting insulin dose: three clean nights in a row that all rise, or all fall, on the
 * same dose propose a 10% step. Only advice: nothing here changes a dose, and accept and dismiss just
 * record the time and the newest night counted. The next advice needs three nights after that one.
 *
 * <p>The long-acting dose comes first (stage BASAL) while it is known to be wrong, and also while the
 * twin has nothing to propose and the dose is not confirmed by three flat nights. That second reason
 * does not hold right after a change of coefficients: while it is being verified, or until the twin
 * is fitted again. ISF and carb-ratio proposals wait for the end of the stage.
 */
@Service
public class BasalSuggestionService {

    static final int NIGHTS_NEEDED = 3;
    static final int COOLDOWN_DAYS = 3;
    private static final double STEP = 0.10;

    private final BasalNightHistory nightHistory;
    private final UserSettingsService userSettingsService;
    private final TwinProposalSource twinProposalSource;
    private final BasalSuggestionStateRepository stateRepository;
    private final CoefficientVerificationRepository verificationRepository;
    private final FeatureToggleConfig toggles;
    private final Clock clock;

    @Autowired
    public BasalSuggestionService(BasalNightHistory nightHistory, UserSettingsService userSettingsService,
                                  TwinProposalSource twinProposalSource,
                                  BasalSuggestionStateRepository stateRepository,
                                  CoefficientVerificationRepository verificationRepository,
                                  FeatureToggleConfig toggles) {
        this(nightHistory, userSettingsService, twinProposalSource, stateRepository, verificationRepository, toggles,
                Clock.systemUTC());
    }

    BasalSuggestionService(BasalNightHistory nightHistory, UserSettingsService userSettingsService,
                           TwinProposalSource twinProposalSource, BasalSuggestionStateRepository stateRepository,
                           CoefficientVerificationRepository verificationRepository, FeatureToggleConfig toggles,
                           Clock clock) {
        this.nightHistory = nightHistory;
        this.userSettingsService = userSettingsService;
        this.twinProposalSource = twinProposalSource;
        this.stateRepository = stateRepository;
        this.verificationRepository = verificationRepository;
        this.toggles = toggles;
        this.clock = clock;
    }

    /**
     * What the last nights say, before the cooldown.
     *
     * @param noProposal why there is no {@code proposedUnits}, for the user; null when there is one
     */
    private record Advice(boolean basalStage, Verdict verdict, int cleanNights, Double currentUnits,
                          Integer proposedUnits, String noProposal, List<Night> clean, List<String> blockers) {}

    @Transactional(readOnly = true)
    public BasalSuggestionDTO getSuggestion(UUID userId) {
        BasalSuggestionState state = stateOf(userId);
        return toDto(advise(userId, state), isCooling(state));
    }

    private static BasalSuggestionDTO toDto(Advice advice, boolean cooling) {
        return new BasalSuggestionDTO(advice.basalStage() && !cooling,
                advice.basalStage() ? "BASAL" : "COEFFICIENTS", advice.cleanNights(), advice.blockers(),
                advice.verdict() == null ? null : advice.verdict().name(),
                advice.currentUnits(), cooling ? null : advice.proposedUnits(),
                advice.clean().stream().limit(NIGHTS_NEEDED).map(BasalSuggestionService::toDto).toList());
    }

    private BasalSuggestionState stateOf(UUID userId) {
        return stateRepository.findById(userId).orElseGet(() -> new BasalSuggestionState(userId, null, null));
    }

    private boolean isCooling(BasalSuggestionState state) {
        return state.getLastActionAt() != null
                && LocalDateTime.now(clock).isBefore(state.getLastActionAt().plusDays(COOLDOWN_DAYS));
    }

    /**
     * Whether ISF and carb-ratio proposals have to wait for the long-acting dose. In a transaction of its
     * own, so that a failure here cannot mark the caller's rollback-only.
     */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public boolean holdsBackCoefficients(UUID userId) {
        return toggles.isTwinProposalsEnabled() && advise(userId, stateOf(userId)).basalStage();
    }

    @Transactional
    public void accept(UUID userId) {
        BasalSuggestionState state = stateOf(userId);
        requireNotCooling(state);
        Advice advice = advise(userId, state);
        if (advice.noProposal() != null) throw new IllegalStateException(advice.noProposal());
        recordAction(state, advice);
    }

    @Transactional
    public void dismiss(UUID userId) {
        BasalSuggestionState state = stateOf(userId);
        requireNotCooling(state);
        Advice advice = advise(userId, state);
        if (!advice.basalStage()) {
            throw new IllegalStateException("There is no basal suggestion to dismiss");
        }
        recordAction(state, advice);
    }

    private void requireNotCooling(BasalSuggestionState state) {
        if (isCooling(state)) {
            throw new IllegalStateException("The basal suggestion was already answered in the last "
                    + COOLDOWN_DAYS + " days");
        }
    }

    /** Hiding mere progress answers no advice, so the nights collected so far go on counting. */
    private void recordAction(BasalSuggestionState state, Advice advice) {
        LocalDate answered = isWrong(advice.verdict()) ? advice.clean().getFirst().date() : state.getAnsweredNight();
        stateRepository.save(new BasalSuggestionState(state.getUserId(), LocalDateTime.now(clock), answered));
    }

    private static boolean isWrong(Verdict verdict) {
        return verdict == Verdict.RISING || verdict == Verdict.FALLING;
    }

    /** How many of the latest nights in a row agree, at most {@link #NIGHTS_NEEDED}. */
    private static int agreeing(List<Night> clean) {
        return (int) clean.stream().limit(NIGHTS_NEEDED)
                .takeWhile(n -> n.result().verdict() == clean.getFirst().result().verdict()
                        && n.units().equals(clean.getFirst().units()))
                .count();
    }

    private static Verdict verdictOf(List<Night> clean) {
        return agreeing(clean) == NIGHTS_NEEDED ? clean.getFirst().result().verdict() : null;
    }

    private Advice advise(UUID userId, BasalSuggestionState state) {
        UserSettingsDTO settings = userSettingsService.getUserSettings(userId);
        History history = nightHistory.load(userId, settings);
        List<Night> all = history.cleanSinceDoseChange();
        // The nights the user already answered for advise nothing again. While the answer hides the card
        // they are still reported.
        LocalDate answered = isCooling(state) ? null : state.getAnsweredNight();
        List<Night> clean = answered == null ? all : all.stream().filter(n -> n.date().isAfter(answered)).toList();
        Night newest = clean.isEmpty() ? null : clean.getFirst();
        int agreeing = agreeing(clean);
        Verdict verdict = verdictOf(clean);
        boolean split = clean.stream().limit(agreeing).anyMatch(Night::split);
        Double units = newest == null || split ? null : newest.units();

        Integer proposed = null;
        String noProposal = null;
        if (verdict == null) {
            noProposal = "There are not enough matching nights yet";
        } else if (verdict == Verdict.FLAT) {
            noProposal = "The long-acting dose holds glucose flat, there is nothing to change";
        } else if (split) {
            noProposal = "The long-acting dose was split or logged twice, so its size is unclear";
        } else if (verdict == Verdict.RISING && history.lowSeen()) {
            noProposal = "A recent low glucose at night rules out an increase";
        } else {
            proposed = step(units, verdict == Verdict.RISING);
            if (proposed == null) noProposal = "The long-acting dose is already at the lowest step";
        }
        // From every night, answered for or not: an answer does not make a wrong dose right.
        Verdict standing = verdictOf(all);
        boolean basalStage = isWrong(standing) || (standing != Verdict.FLAT && !twinWorks(userId, settings));
        List<String> blockers = verdict != null ? List.of()
                : history.nights().stream().limit(NIGHTS_NEEDED).flatMap(n -> n.result().blockers().stream())
                .distinct().sorted().map(Blocker::code).toList();
        return new Advice(basalStage, verdict, agreeing, units, proposed, noProposal, clean, blockers);
    }

    /** Whether the twin has something to propose, or has nothing only because a change was just made. */
    private boolean twinWorks(UUID userId, UserSettingsDTO settings) {
        return twinProposalSource.propose(userId, settings).filter(p -> !p.isEmpty()).isPresent()
                || twinProposalSource.isAwaitingRefit(userId)
                || verificationRepository.findFirstByUserIdAndStatusIn(userId,
                        List.of(Status.RUNNING, Status.AWAITING_DECISION)).isPresent();
    }

    /**
     * 10% up or down in whole units, by at least 1 U and never below 1 U; null when that leaves the dose
     * where it is. From a half-unit dose the increase is the smaller of the two whole steps.
     */
    static Integer step(double units, boolean up) {
        long target = up ? Math.max(Math.round(units * (1 + STEP)), (long) Math.floor(units + 1))
                : Math.max(1, Math.min(Math.round(units * (1 - STEP)), (long) Math.floor(units - 1)));
        return up ? target > units ? (int) target : null
                : target < units ? (int) target : null;
    }

    private static BasalSuggestionDTO.Night toDto(Night n) {
        BasalNightWindow.Span span = n.result().span().orElseThrow();
        return new BasalSuggestionDTO.Night(n.date(), n.result().verdict().name(),
                round1(span.startMmol()), round1(span.endMmol()), round1(span.hours()));
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
