package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.CoefficientSet;
import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
import che.glucosemonitorbe.coefficients.ProposalToken;
import che.glucosemonitorbe.coefficients.Status;
import che.glucosemonitorbe.coefficients.TwinProposalSource;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.dto.CarbRatioWindowEstimate;
import che.glucosemonitorbe.dto.IsfMealWindowDTO;
import che.glucosemonitorbe.dto.IsfMealWindowProfileResponse;
import che.glucosemonitorbe.dto.IsfMealWindowSuggestionDTO;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.IsfMealWindowSuggestion;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Builds the morning per-meal-window ISF suggestion banner.
 *
 * <p>Show when: digital twin has been fitted (enough calibration data), at least
 * {@link #MIN_WINDOWS_WITH_DATA} observational windows have data, at least one
 * proposed ISF differs materially from current settings, and accept/dismiss was
 * not within the last {@link #CADENCE_DAYS} days.</p>
 *
 * <p>With coefficient verification enabled, an accept opens a {@link #VERIFICATION_DAYS}-day check;
 * until it is closed the banner is hidden and further accepts are refused. Values the user restored
 * away from are not proposed again for {@link #REJECTED_DAYS} days.</p>
 *
 * <p>With twin proposals enabled the proposals come from {@link TwinProposalSource} only, never from
 * the history estimators, and a window's ISF and coefficient are proposed and accepted together.</p>
 *
 * <p>An accept that echoes the suggestion's token is refused once the suggestion has changed.</p>
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class IsfMealWindowSuggestionService {

    public static final int CADENCE_DAYS = 3;
    /**
     * At least this many meal windows must have observational ISF before the banner can show.
     * One calibrated window with a material delta is enough to surface a morning review.
     */
    public static final int MIN_WINDOWS_WITH_DATA = 1;
    /** Absolute mmol/L/U difference required to bother the user. */
    public static final double MIN_DELTA_ISF = 0.15;
    /** A ratio proposal moves at most this fraction away from the current ratio. */
    public static final double RATIO_STEP_CAP = 0.20;
    /** With verification enabled, an ISF proposal moves at most this fraction away from the current ISF. */
    public static final double ISF_STEP_CAP = 0.20;
    /** How long accepted coefficients are verified by forecast. */
    public static final int VERIFICATION_DAYS = 3;
    /** How long values the user rejected by restoring the previous ones are not proposed again. */
    public static final int REJECTED_DAYS = 7;
    /** A ratio proposal closer than this fraction to a rejected ratio is the same proposal. */
    private static final double REJECTED_RATIO_TOLERANCE = 0.10;
    /** Ratios of the previous and the accepted set this close [g/U] mean the change left the ratio alone. */
    private static final double SAME_RATIO_TOLERANCE = 0.05;
    private static final String ONE_OPEN_VERIFICATION_INDEX = "uq_coefficient_verifications_one_open";
    /** Relative g/U change required for a ratio line to count as material. */
    public static final double MIN_RATIO_CHANGE = 0.10;
    private static final double MIN_USABLE_RATIO = 3.0;
    private static final double MAX_USABLE_RATIO = 30.0;
    private static final double MIN_CSF = 0.2;
    private static final double MAX_CSF = 10.0;
    private static final String SOURCE_TWIN = "TWIN";
    private static final String SOURCE_HISTORY = "HISTORY";

    private final IsfMealWindowProfileService profileService;
    private final UserSettingsService userSettingsService;
    private final UserDigitalTwinRepository twinRepository;
    private final IsfMealWindowSuggestionRepository suggestionRepository;
    private final CarbRatioMealWindowProfileService carbRatioProfileService;
    private final FeatureToggleConfig featureToggleConfig;
    private final CoefficientVerificationRepository verificationRepository;
    private final TwinProposalSource twinProposalSource;

    @Transactional(readOnly = true)
    public IsfMealWindowSuggestionDTO getSuggestion(UUID userId) {
        Optional<UserDigitalTwin> twinOpt = twinRepository.findByUserId(userId);
        boolean twinReady = twinOpt.map(t -> t.getFittedAt() != null).orElse(false);
        boolean twinApplied = twinOpt.map(t -> Boolean.TRUE.equals(t.getApplied())).orElse(false);

        IsfMealWindowProfileResponse profile = profileService.getProfile(userId);
        UserSettingsDTO settings = userSettingsService.getUserSettings(userId);
        boolean fromTwin = featureToggleConfig.isTwinProposalsEnabled();
        Map<MealWindow, TwinProposalSource.TwinProposal> twin = null;
        if (fromTwin) {
            Optional<Map<MealWindow, TwinProposalSource.TwinProposal>> proposed =
                    twinProposalSource.propose(userId, settings);
            twinApplied = proposed.isPresent();
            twin = proposed.orElse(Map.of());
        }
        List<CarbRatioWindowEstimate> ratios = fromTwin ? List.of() : carbRatioProfileService.getProfile(userId);
        List<IsfMealWindowSuggestionDTO.WindowProposal> proposals =
                buildProposals(userId, profile, settings, ratios, twin, twinReady);

        long withData = proposals.stream().filter(IsfMealWindowSuggestionDTO.WindowProposal::isHasData).count();
        boolean materialChange = proposals.stream()
                .filter(IsfMealWindowSuggestionDTO.WindowProposal::isHasData)
                .anyMatch(p -> Math.abs(p.getProposedIsf() - p.getCurrentIsf()) >= MIN_DELTA_ISF);

        IsfMealWindowSuggestion cadence = suggestionRepository.findById(userId).orElse(null);
        LocalDateTime lastAction = latestAction(cadence);
        LocalDateTime nextEligible = lastAction == null ? null : lastAction.plusDays(CADENCE_DAYS);
        boolean cadenceOk = lastAction == null || !LocalDateTime.now().isBefore(nextEligible);

        boolean isfQualifies = twinReady && withData >= MIN_WINDOWS_WITH_DATA && materialChange;
        boolean ratioQualifies = proposals.stream().anyMatch(IsfMealWindowSuggestionService::isRatioMaterial);

        String blocked = applyBlockedReason(userId);
        String suppress = null;
        if (blocked != null) {
            suppress = blocked;
        } else if (!isfQualifies && !ratioQualifies) {
            if (!twinReady) {
                suppress = "twin_not_ready";
            } else if (!fromTwin && withData < MIN_WINDOWS_WITH_DATA) {
                suppress = "insufficient_window_data";
            } else {
                suppress = "no_material_change";
            }
        } else if (!cadenceOk) {
            suppress = "cadence";
        }

        boolean show = suppress == null;

        return IsfMealWindowSuggestionDTO.builder()
                .show(show)
                .suppressReason(suppress)
                .twinReady(twinReady)
                .twinApplied(twinApplied)
                .source(fromTwin ? SOURCE_TWIN : SOURCE_HISTORY)
                .proposalToken(ProposalToken.of(settings,
                        fromTwin ? twinOpt.map(UserDigitalTwin::getFittedAt).orElse(null) : null, proposals))
                .windows(proposals)
                .historyDays(profile.getHistoryDays())
                .minWeightedSamples(profile.getMinWeightedSamples())
                .cadenceDays(CADENCE_DAYS)
                .nextEligibleAt(cadenceOk ? null : nextEligible)
                .applyBlockedReason(blocked)
                .build();
    }

    @Transactional
    public void accept(UUID userId, boolean includeRatios, String proposalToken) {
        if (applyBlockedReason(userId) != null) {
            throw new IllegalStateException("Coefficient verification is in progress");
        }
        IsfMealWindowSuggestionDTO suggestion = getSuggestion(userId);
        // A null token is an older client.
        if (proposalToken != null && !proposalToken.equals(suggestion.getProposalToken())) {
            throw new IllegalStateException("The suggestion has changed, please review it again");
        }

        UserSettingsDTO settings = userSettingsService.getUserSettings(userId);
        UserSettingsDTO patch = new UserSettingsDTO();
        patch.setIsf(settings.getIsf());
        patch.setCarbHalfLife(settings.getCarbHalfLife());
        patch.setMaxCOBDuration(settings.getMaxCOBDuration());
        patch.setBodyWeightKg(settings.getBodyWeightKg());
        // Preserve existing overrides, then overwrite windows that have proposals.
        patch.setIsfBreakfast(settings.getIsfBreakfast());
        patch.setIsfLunch(settings.getIsfLunch());
        patch.setIsfDinner(settings.getIsfDinner());
        patch.setIsfNight(settings.getIsfNight());
        // Keep the coefficients; the ratio moves with the ISF unless a ratio proposal rewrites its CSF.
        patch.setCsfBreakfast(settings.getCsfBreakfast());
        patch.setCsfLunch(settings.getCsfLunch());
        patch.setCsfDinner(settings.getCsfDinner());
        patch.setCsfNight(settings.getCsfNight());

        // A twin proposal is one fit of both numbers: its coefficient goes in with its ISF, asked for or not.
        boolean applyRatios = includeRatios || SOURCE_TWIN.equals(suggestion.getSource());
        boolean applied = false;
        List<IsfMealWindowSuggestionDTO.WindowProposal> ratioProposals = new ArrayList<>();
        for (IsfMealWindowSuggestionDTO.WindowProposal w : suggestion.getWindows()) {
            MealWindow mw = MealWindow.valueOf(w.getMealWindow());
            // proposedIsf is already null when the twin is not ready.
            if (suggestion.isTwinReady() && w.isHasData() && w.getProposedIsf() != null) {
                switch (mw) {
                    case BREAKFAST -> patch.setIsfBreakfast(w.getProposedIsf());
                    case LUNCH -> patch.setIsfLunch(w.getProposedIsf());
                    case DINNER -> patch.setIsfDinner(w.getProposedIsf());
                    case NIGHT -> patch.setIsfNight(w.getProposedIsf());
                }
                applied = true;
            }
            if (applyRatios && w.isRatioHasData() && w.getProposedGramsPerUnit() != null
                    && w.getProposedCsf() != null) {
                ratioProposals.add(w);
                applied = true;
            }
        }
        // After every proposed ISF is in the patch, so the coefficient is priced against the new ISF.
        for (IsfMealWindowSuggestionDTO.WindowProposal w : ratioProposals) {
            patch.setCsfFromRatio(MealWindow.valueOf(w.getMealWindow()), w.getProposedGramsPerUnit());
        }
        // A change of nothing has nothing to verify: both forecasts would be the same.
        boolean unchanged = featureToggleConfig.isCoefficientVerificationEnabled()
                && CoefficientSet.of(patch).sameAs(CoefficientSet.of(settings));
        if (!applied || unchanged) {
            throw new IllegalStateException("Nothing to apply");
        }
        UserSettingsDTO saved = userSettingsService.saveUserSettings(userId, patch);
        LocalDateTime acceptedAt = LocalDateTime.now();
        if (featureToggleConfig.isCoefficientVerificationEnabled()) {
            startVerification(userId, acceptedAt, CoefficientSet.of(settings), CoefficientSet.of(saved));
        }

        IsfMealWindowSuggestion row = suggestionRepository.findById(userId)
                .orElseGet(() -> IsfMealWindowSuggestion.builder().userId(userId).build());
        row.setLastAcceptedAt(acceptedAt);
        suggestionRepository.save(row);
        log.info("Meal-window suggestion accepted userId={} includeRatios={}", userId, includeRatios);
    }

    /** "verification" or "decision" while the last accepted change is still open; null when accept is allowed. */
    private String applyBlockedReason(UUID userId) {
        if (!featureToggleConfig.isCoefficientVerificationEnabled()) return null;
        return verificationRepository
                .findFirstByUserIdAndStatusIn(userId, List.of(Status.RUNNING, Status.AWAITING_DECISION))
                .map(v -> v.getStatus() == Status.AWAITING_DECISION ? "decision" : "verification")
                .orElse(null);
    }

    /**
     * Flushes at once, so a concurrent accept that got past {@link #applyBlockedReason} fails here, inside
     * the transaction: the unchecked exception rolls its settings change back too.
     */
    private void startVerification(UUID userId, LocalDateTime acceptedAt,
                                   CoefficientSet previous, CoefficientSet applied) {
        try {
            verificationRepository.saveAndFlush(CoefficientVerification.builder()
                    .userId(userId)
                    .acceptedAt(acceptedAt)
                    .verifiedUntil(acceptedAt.plusDays(VERIFICATION_DAYS))
                    .previous(previous)
                    .applied(applied)
                    .status(Status.RUNNING)
                    .build());
        } catch (DataIntegrityViolationException e) {
            if (!String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains(ONE_OPEN_VERIFICATION_INDEX)) {
                throw e;
            }
            throw new IllegalStateException("Coefficient verification is in progress", e);
        }
    }

    @Transactional
    public void dismiss(UUID userId) {
        IsfMealWindowSuggestion row = suggestionRepository.findById(userId)
                .orElseGet(() -> IsfMealWindowSuggestion.builder().userId(userId).build());
        row.setLastDismissedAt(LocalDateTime.now());
        suggestionRepository.save(row);
        log.info("ISF meal-window suggestion dismissed userId={}", userId);
    }

    /** The records the user restored away from within the last {@link #REJECTED_DAYS} days. */
    private List<CoefficientVerification> restoredRecords(UUID userId) {
        if (!featureToggleConfig.isCoefficientVerificationEnabled()) return List.of();
        LocalDateTime cutoff = LocalDateTime.now().minusDays(REJECTED_DAYS);
        return verificationRepository.findByUserIdAndStatus(userId, Status.CLOSED_RESTORED).stream()
                .filter(v -> v.getClosedAt() != null && v.getClosedAt().isAfter(cutoff))
                .toList();
    }

    /** Rejected only if the restored change had moved the window's ISF, and the proposal is closer than the margin. */
    private static boolean isRejectedIsf(List<CoefficientVerification> restored, MealWindow w, double proposed,
                                         double baseIsf) {
        for (CoefficientVerification v : restored) {
            double before = effectiveIsf(v.getPrevious(), w, baseIsf);
            double rejected = effectiveIsf(v.getApplied(), w, baseIsf);
            if (!CoefficientSet.same(before, rejected)
                    && Math.abs(proposed - rejected) < MIN_DELTA_ISF - 1e-9) return true;
        }
        return false;
    }

    /** As {@link #isRejectedIsf}, on the ratio: a coefficient re-priced at the same ratio rejects nothing. */
    private static boolean isRejectedRatio(List<CoefficientVerification> restored, MealWindow w, double proposed,
                                           double baseIsf) {
        for (CoefficientVerification v : restored) {
            Double before = effectiveRatio(v.getPrevious(), w, baseIsf);
            Double rejected = effectiveRatio(v.getApplied(), w, baseIsf);
            if (rejected == null || (before != null && Math.abs(rejected - before) <= SAME_RATIO_TOLERANCE)) {
                continue;
            }
            if (Math.abs(proposed - rejected) < REJECTED_RATIO_TOLERANCE * rejected - 1e-9) return true;
        }
        return false;
    }

    /** A window without an ISF override runs on the base ISF. */
    private static double effectiveIsf(CoefficientSet s, MealWindow w, double baseIsf) {
        Double isf = isf(s, w);
        return isf != null && isf > 0 ? isf : baseIsf;
    }

    /** g/U; null without a coefficient. */
    private static Double effectiveRatio(CoefficientSet s, MealWindow w, double baseIsf) {
        Double csf = csf(s, w);
        return csf == null || csf <= 0 ? null : 10.0 * effectiveIsf(s, w, baseIsf) / csf;
    }

    private static Double isf(CoefficientSet s, MealWindow w) {
        return switch (w) {
            case BREAKFAST -> s.isfBreakfast();
            case LUNCH -> s.isfLunch();
            case DINNER -> s.isfDinner();
            case NIGHT -> s.isfNight();
        };
    }

    private static Double csf(CoefficientSet s, MealWindow w) {
        return switch (w) {
            case BREAKFAST -> s.csfBreakfast();
            case LUNCH -> s.csfLunch();
            case DINNER -> s.csfDinner();
            case NIGHT -> s.csfNight();
        };
    }

    private List<IsfMealWindowSuggestionDTO.WindowProposal> buildProposals(
            UUID userId, IsfMealWindowProfileResponse profile, UserSettingsDTO settings,
            List<CarbRatioWindowEstimate> ratios,
            Map<MealWindow, TwinProposalSource.TwinProposal> twin, boolean twinReady) {
        double fallbackIsf = settings.getIsf() != null && settings.getIsf() > 0 ? settings.getIsf() : 2.2;
        List<CoefficientVerification> restored = restoredRecords(userId);
        List<IsfMealWindowSuggestionDTO.WindowProposal> out = new ArrayList<>();
        for (IsfMealWindowDTO w : profile.getWindows()) {
            MealWindow mw = MealWindow.valueOf(w.getMealWindow());
            Double current = currentOverride(settings, mw);
            if (current == null || current <= 0) current = fallbackIsf;
            boolean fromTwin = twin != null;
            TwinProposalSource.TwinProposal t = fromTwin ? twin.get(mw) : null;
            boolean hasData = fromTwin ? t != null && t.isf() != null
                    : twinReady && w.isHasData() && w.getIsfMmolPerU() != null;
            CarbRatioWindowEstimate est = ratios.stream().filter(r -> r.window() == mw).findFirst().orElse(null);
            Double currentRatio = settings.getWindowGramsPerUnit(mw);
            Double learned = fromTwin ? (t == null ? null : t.gramsPerUnit())
                    : (est == null ? null : est.gramsPerUnit());
            // The twin's values are already step-capped by TwinConversion.
            Double currentCsf = settings.getCsf(mw);
            // The ratio TwinConversion capped against, which has a default ISF where the settings have none.
            Double ratioBase = currentCsf != null && currentCsf > 0 ? 10.0 * current / currentCsf : null;
            Double proposedRatio = fromTwin ? (learned == null ? null : roundWithin(learned, ratioBase, 10, RATIO_STEP_CAP))
                    : proposeRatio(currentRatio, learned);
            Double proposedIsf = !hasData ? null
                    : fromTwin ? Double.valueOf(roundWithin(t.isf(), current, 100, ISF_STEP_CAP))
                    : Double.valueOf(proposeIsf(current, w.getIsfMmolPerU()));
            // ISF and coefficient of one twin fit stand or fall together.
            boolean paired = fromTwin && proposedIsf != null && proposedRatio != null;
            if (fromTwin && proposedRatio != null && !isUsableRatio(proposedRatio)) {
                proposedRatio = null;
            }
            // Before the coefficient is priced: a rejected ISF must not reach it.
            if (proposedIsf != null && isRejectedIsf(restored, mw, proposedIsf, fallbackIsf)) {
                proposedIsf = null;
                hasData = false;
            }
            if (proposedRatio != null && isRejectedRatio(restored, mw, proposedRatio, fallbackIsf)) {
                proposedRatio = null;
            }
            double isfForCsf = proposedIsf != null ? proposedIsf : round2(current);
            Double proposedCsf = null;
            if (proposedRatio != null) {
                double rawCsf = 10.0 * isfForCsf / proposedRatio;
                if (rawCsf >= MIN_CSF && rawCsf <= MAX_CSF) {
                    proposedCsf = round2(rawCsf);
                } else {
                    // saveUserSettings skips bean validation and the DB CHECK would reject it: no proposal.
                    proposedRatio = null;
                }
            }
            if (proposedCsf == null && proposedIsf != null && currentCsf != null && currentCsf > 0
                    && !isUsableRatio(10.0 * proposedIsf / currentCsf)) {
                // The ratio follows the ISF: a proposal that would push it outside 3-30 g/U (dosing off) is dropped.
                proposedIsf = null;
                hasData = false;
            }
            if (paired && (proposedIsf == null || proposedRatio == null)) {
                proposedIsf = null;
                proposedRatio = null;
                proposedCsf = null;
                hasData = false;
            }
            Double impliedRatio = null;
            double csfAfter = proposedCsf != null ? proposedCsf : (currentCsf != null ? currentCsf : 0.0);
            if (csfAfter > 0) {
                impliedRatio = Math.round(10.0 * (proposedIsf != null ? proposedIsf : round2(current)) / csfAfter * 10.0) / 10.0;
            }
            out.add(IsfMealWindowSuggestionDTO.WindowProposal.builder()
                    .mealWindow(w.getMealWindow())
                    .proposedIsf(proposedIsf)
                    .currentIsf(round2(current))
                    .hasData(hasData)
                    .weightedSamples(fromTwin ? Double.valueOf(t == null ? 0 : t.isfEvents()) : w.getWeightedSamples())
                    .currentGramsPerUnit(currentRatio)
                    .currentCsf(currentCsf)
                    .impliedGramsPerUnit(impliedRatio)
                    .proposedCsf(proposedCsf)
                    .proposedGramsPerUnit(proposedRatio)
                    .ratioHasData(learned != null && proposedRatio != null)
                    .ratioSamples(fromTwin ? (t == null ? 0 : t.agEvents()) : (est == null ? 0 : est.sampleCount()))
                    .build());
        }
        return out;
    }

    /** Learned ISF, rounded to 0.01; step-capped around the current value when verification is enabled. */
    private double proposeIsf(double current, double learned) {
        if (!featureToggleConfig.isCoefficientVerificationEnabled()) return round2(learned);
        return round2(Math.max(current * (1 - ISF_STEP_CAP), Math.min(current * (1 + ISF_STEP_CAP), learned)));
    }

    private static boolean isUsableRatio(Double v) {
        return v != null && v >= MIN_USABLE_RATIO - 1e-9 && v <= MAX_USABLE_RATIO + 1e-9;
    }

    /** Learned ratio, step-capped around a usable current value, rounded to 0.1; null without data. */
    private static Double proposeRatio(Double current, Double learned) {
        if (learned == null) return null;
        double proposed = learned;
        if (isUsableRatio(current)) {
            proposed = Math.max(current * (1 - RATIO_STEP_CAP), Math.min(current * (1 + RATIO_STEP_CAP), learned));
        }
        return round1(proposed);
    }

    private static boolean isRatioMaterial(IsfMealWindowSuggestionDTO.WindowProposal p) {
        if (!p.isRatioHasData() || p.getProposedGramsPerUnit() == null) return false;
        Double current = p.getCurrentGramsPerUnit();
        if (!isUsableRatio(current)) return true;
        return Math.abs(p.getProposedGramsPerUnit() - current) >= MIN_RATIO_CHANGE * current;
    }

    private static Double currentOverride(UserSettingsDTO s, MealWindow w) {
        return switch (w) {
            case BREAKFAST -> s.getIsfBreakfast();
            case LUNCH -> s.getIsfLunch();
            case DINNER -> s.getIsfDinner();
            case NIGHT -> s.getIsfNight();
        };
    }

    private static LocalDateTime latestAction(IsfMealWindowSuggestion row) {
        if (row == null) return null;
        LocalDateTime a = row.getLastAcceptedAt();
        LocalDateTime d = row.getLastDismissedAt();
        if (a == null) return d;
        if (d == null) return a;
        return a.isAfter(d) ? a : d;
    }

    /**
     * {@code v} rounded to {@code 1/scale}; towards {@code current} instead where the nearest value
     * would be more than {@code cap} away from it.
     */
    private static double roundWithin(double v, Double current, int scale, double cap) {
        double rounded = Math.round(v * scale) / (double) scale;
        if (current == null) return rounded;
        double max = current * (1 + cap);
        double min = current * (1 - cap);
        if (rounded > max + 1e-9) return Math.floor(max * scale + 1e-9) / scale;
        if (rounded < min - 1e-9) return Math.ceil(min * scale - 1e-9) / scale;
        return rounded;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
