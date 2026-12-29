package che.glucosemonitorbe.service;

import che.glucosemonitorbe.basal.BasalSuggestionService;
import che.glucosemonitorbe.coefficients.CoefficientSet;
import che.glucosemonitorbe.coefficients.CoefficientVerification;
import che.glucosemonitorbe.coefficients.CoefficientVerificationRepository;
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
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.hovorka.AbsorptionModel;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Proposals taken from the digital twin (flag twin-proposals-enabled). */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TwinProposalSuggestionTest {

    private static final LocalDateTime FITTED = LocalDateTime.of(2026, 12, 28, 3, 0, 0, 123_456_000);

    @Mock private IsfMealWindowProfileService profileService;
    @Mock private UserSettingsService userSettingsService;
    @Mock private UserDigitalTwinRepository twinRepository;
    @Mock private IsfMealWindowSuggestionRepository suggestionRepository;
    @Mock private CarbRatioMealWindowProfileService carbRatioProfileService;
    @Mock private CoefficientVerificationRepository verificationRepository;
    @Mock private TwinWindowScaleRepository windowScaleRepository;
    @Mock private BasalSuggestionService basalService;

    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private final UUID userId = UUID.randomUUID();
    private IsfMealWindowSuggestionService service;

    @BeforeEach
    void setUp() {
        toggles.setDigitalTwinEnabled(true);
        toggles.setCoefficientVerificationEnabled(true);
        toggles.setTwinProposalsEnabled(true);
        toggles.setGammaAbsorptionEnabled(true);
        service = new IsfMealWindowSuggestionService(profileService, userSettingsService, twinRepository,
                suggestionRepository, carbRatioProfileService, toggles, verificationRepository,
                new TwinProposalSource(twinRepository, windowScaleRepository, toggles), basalService);
        // History would propose ISF 3.0 and 6 g/U in every window.
        when(profileService.getProfile(userId)).thenReturn(IsfMealWindowProfileResponse.builder()
                .windows(Arrays.stream(MealWindow.values()).map(w -> IsfMealWindowDTO.builder()
                        .mealWindow(w.name()).isfMmolPerU(3.0).hasData(true).weightedSamples(8.0).build()).toList())
                .historyDays(14).minWeightedSamples(7.0).build());
        when(carbRatioProfileService.getProfile(userId)).thenReturn(Arrays.stream(MealWindow.values())
                .map(w -> new CarbRatioWindowEstimate(w, 6.0, 6)).toList());
        settings(2.0, 2.0); // ISF 2.0, CSF 2.0 -> 10 g/U
        evidence(FITTED); // enough events for the day-wide scales, no window with its own
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
    }

    @Test
    void flagOffKeepsHistoryProposals() {
        toggles.setTwinProposalsEnabled(false);
        twin(1.1, 1.0);

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.getSource()).isEqualTo("HISTORY");
        assertThat(breakfast(dto).getProposedIsf()).isEqualTo(2.4);
        assertThat(breakfast(dto).getProposedGramsPerUnit()).isEqualTo(8.0);
        verifyNoInteractions(windowScaleRepository);
    }

    @Test
    void unmetFlagBehavesAsOff() {
        toggles.setDigitalTwinEnabled(false);
        twin(1.1, 1.0);

        assertThat(service.getSuggestion(userId).getSource()).isEqualTo("HISTORY");
    }

    @Test
    void windowScaleWinsOverDayWide() {
        twin(1.1, 1.0);
        rows(row(MealWindow.BREAKFAST, 0.9, null, FITTED));

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.getSource()).isEqualTo("TWIN");
        assertThat(breakfast(dto).getProposedIsf()).isEqualTo(1.8);
        assertThat(breakfast(dto).getWeightedSamples()).isEqualTo(4.0);
        assertThat(window(dto, MealWindow.LUNCH).getProposedIsf()).isEqualTo(2.2);
        verify(carbRatioProfileService, never()).getProfile(any());
    }

    @Test
    void rowsOfAnotherFitAreIgnored() {
        twin(1.1, 1.0);
        rows(row(MealWindow.BREAKFAST, 0.9, 1.2, FITTED.minusDays(1)), row(MealWindow.LUNCH, null, null, FITTED));

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isEqualTo(2.2);
        assertThat(b.getProposedGramsPerUnit()).isNull();
    }

    @Test
    void dayWideOneProposesNothing() {
        twin(1.0, 1.0);

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isFalse();
        assertThat(dto.getSuppressReason()).isEqualTo("no_material_change");
        assertThat(dto.getWindows()).hasSize(4).allSatisfy(w -> {
            assertThat(w.isHasData()).isFalse();
            assertThat(w.getProposedIsf()).isNull();
            assertThat(w.getProposedGramsPerUnit()).isNull();
            assertThat(w.isRatioHasData()).isFalse();
        });
    }

    @Test
    void dayWideIsfNeedsThreeEventsInTotal() {
        twin(0.8, 1.25);
        rows(events(MealWindow.BREAKFAST, 1, 2), events(MealWindow.LUNCH, 1, 1));

        assertThat(service.getSuggestion(userId).getWindows()).allSatisfy(w -> {
            assertThat(w.getProposedIsf()).isNull();
            assertThat(w.getProposedGramsPerUnit()).isEqualTo(8.0);
        });

        rows(events(MealWindow.BREAKFAST, 2, 2), events(MealWindow.LUNCH, 1, 1));
        assertThat(window(service.getSuggestion(userId), MealWindow.NIGHT).getProposedIsf()).isEqualTo(1.6);
    }

    @Test
    void dayWideCarbScaleNeedsThreeEventsInTotal() {
        twin(0.8, 1.25);
        rows(events(MealWindow.DINNER, 3, 2));

        // Without the carb scale the coefficient stays and the ratio follows the ISF.
        assertThat(service.getSuggestion(userId).getWindows()).allSatisfy(w -> {
            assertThat(w.getProposedIsf()).isEqualTo(1.6);
            assertThat(w.getProposedGramsPerUnit()).isNull();
        });
    }

    @Test
    void noRowsOfThisFitMeanNoDayWideProposal() {
        twin(0.8, 1.25);
        evidence(FITTED.minusDays(1));

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.getSuppressReason()).isEqualTo("no_material_change");
        assertThat(dto.getWindows()).allSatisfy(w -> {
            assertThat(w.getProposedIsf()).isNull();
            assertThat(w.getProposedGramsPerUnit()).isNull();
        });
    }

    @Test
    void neutralScalesWithoutRowsAwaitARefit() {
        TwinProposalSource source = new TwinProposalSource(twinRepository, windowScaleRepository, toggles);
        rows();
        assertThat(source.isAwaitingRefit(userId)).as("never fitted").isFalse();
        twin(1.0, 1.0);
        assertThat(source.isAwaitingRefit(userId)).isTrue();
        twin(1.1, 1.0);
        assertThat(source.isAwaitingRefit(userId)).as("not reset").isFalse();

        twin(1.0, 1.0);
        rows(row(MealWindow.LUNCH, null, null, FITTED));
        assertThat(source.isAwaitingRefit(userId)).as("fitted, with nothing to propose").isFalse();
    }

    @Test
    void twinNotAppliedSuppressesBanner() {
        twin(1.1, 1.2).setApplied(false);

        assertNoProposals("no_material_change");
    }

    @Test
    void twinFittedUnderAnotherAbsorptionModelIsNotApplied() {
        twin(1.1, 1.2).setAbsorptionModel(AbsorptionModel.DALLA_MAN.name());

        assertNoProposals("no_material_change");
    }

    @Test
    void neverFittedTwinIsNotReady() {
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.empty());

        assertNoProposals("twin_not_ready");
    }

    private void assertNoProposals(String reason) {
        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isFalse();
        assertThat(dto.isTwinApplied()).isFalse();
        assertThat(dto.getSuppressReason()).isEqualTo(reason);
        assertThat(dto.getWindows()).allSatisfy(w -> {
            assertThat(w.getProposedIsf()).isNull();
            assertThat(w.getProposedGramsPerUnit()).isNull();
        });
        assertThatThrownBy(() -> service.accept(userId, true, null)).isInstanceOf(IllegalStateException.class);
        verify(userSettingsService, never()).saveUserSettings(any(), any());
    }

    @Test
    void isfOnlyScaleKeepsTheCoefficient() {
        twin(1.5, 1.0);

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isEqualTo(2.4); // capped at 20%
        assertThat(b.getProposedCsf()).isNull();
        assertThat(b.getImpliedGramsPerUnit()).isEqualTo(12.0);
    }

    @Test
    void carbOnlyScaleProposesTheRatioAlone() {
        twin(1.0, 1.25);
        rows(row(MealWindow.BREAKFAST, null, 1.25, FITTED));

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isNull();
        assertThat(b.isHasData()).isFalse();
        assertThat(b.getProposedGramsPerUnit()).isEqualTo(8.0);
        assertThat(b.getProposedCsf()).isEqualTo(2.5);
        assertThat(b.getRatioSamples()).isEqualTo(5);
        assertThat(service.getSuggestion(userId).isShow()).isTrue();
    }

    @Test
    void acceptWithoutRatiosStillWritesTheCoefficientWithTheIsf() {
        twin(1.1, 1.1); // the ratio does not move, the coefficient does

        service.accept(userId, false, null);

        UserSettingsDTO patch = savedPatch();
        assertThat(patch.getIsfBreakfast()).isEqualTo(2.2);
        assertThat(patch.getCsfBreakfast()).isCloseTo(2.2, within(1e-9));
        assertThat(patch.getGramsPerUnitBreakfast()).isCloseTo(10.0, within(1e-9));
    }

    @Test
    void acceptWithoutRatiosAppliesACarbOnlyProposal() {
        twin(1.0, 1.25);

        service.accept(userId, false, null);

        assertThat(savedPatch().getCsfBreakfast()).isCloseTo(2.5, within(1e-9));
    }

    @Test
    void coefficientOutOfRangeDropsTheWholeWindow() {
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsOf(3.0, 9.0)); // 3.33 g/U
        twin(1.2, 1.26); // ISF 3.6, ratio 3.17, CSF 11.3

        assertDropped(breakfast(service.getSuggestion(userId)));
    }

    @Test
    void ratioOutOfRangeDropsTheWholeWindow() {
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsOf(2.0, 6.5)); // 3.08 g/U
        twin(1.05, 1.2); // ratio 2.69, CSF 7.8

        assertDropped(breakfast(service.getSuggestion(userId)));
    }

    @Test
    void thresholdsStillHold() {
        twin(1.07, 1.0); // +0.14 mmol/L/U
        assertThat(service.getSuggestion(userId).getSuppressReason()).isEqualTo("no_material_change");

        twin(1.0, 1.09); // 10 -> 9.2 g/U
        assertThat(service.getSuggestion(userId).getSuppressReason()).isEqualTo("no_material_change");
    }

    @Test
    void cadenceStillHolds() {
        twin(1.1, 1.0);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.of(IsfMealWindowSuggestion.builder()
                .userId(userId).lastDismissedAt(LocalDateTime.now().minusDays(1)).build()));

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.getSource()).isEqualTo("TWIN");
        assertThat(dto.getSuppressReason()).isEqualTo("cadence");
    }

    @Test
    void applyBlockStillHolds() {
        twin(1.1, 1.0);
        when(verificationRepository.findFirstByUserIdAndStatusIn(
                userId, List.of(Status.RUNNING, Status.AWAITING_DECISION)))
                .thenReturn(Optional.of(CoefficientVerification.builder().status(Status.RUNNING).build()));

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.getSuppressReason()).isEqualTo("verification");
        assertThatThrownBy(() -> service.accept(userId, false, null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectedIsfDropsItsCoefficientToo() {
        twin(1.1, 1.25);
        restored(new CoefficientSet(2.0, null, null, null, 2.0, null, null, null),
                new CoefficientSet(2.2, null, null, null, 2.2, null, null, null));

        assertDropped(breakfast(service.getSuggestion(userId)));
    }

    @Test
    void rejectedRatioDropsItsIsfToo() {
        twin(1.1, 1.25); // ISF 2.2, ratio 8.8
        restored(new CoefficientSet(2.0, null, null, null, 2.0, null, null, null),
                new CoefficientSet(2.8, null, null, null, 3.2, null, null, null)); // 8.75 g/U

        assertDropped(breakfast(service.getSuggestion(userId)));
    }

    @Test
    void acceptOfTheShownProposalGoesThrough() {
        twin(1.1, 1.0);
        String token = service.getSuggestion(userId).getProposalToken();

        service.accept(userId, false, token);

        assertThat(savedPatch().getIsfBreakfast()).isEqualTo(2.2);
    }

    @Test
    void refitBetweenGetAndAcceptIsRefused() {
        twin(1.1, 1.0);
        String token = service.getSuggestion(userId).getProposalToken();
        twin(1.15, 1.0);

        assertRefused(token);
    }

    @Test
    void refitWithTheSameValuesIsAlsoRefused() {
        twin(1.1, 1.0);
        String token = service.getSuggestion(userId).getProposalToken();
        twin(1.1, 1.0).setFittedAt(FITTED.plusDays(1));
        evidence(FITTED.plusDays(1));

        assertRefused(token);
    }

    @Test
    void coefficientsChangedBetweenGetAndAcceptAreRefused() {
        twin(1.1, 1.0);
        String token = service.getSuggestion(userId).getProposalToken();
        settings(2.0, 2.5);

        assertRefused(token);
    }

    @Test
    void historyProposalsCarryATokenToo() {
        toggles.setTwinProposalsEnabled(false);
        twin(1.1, 1.0);
        String token = service.getSuggestion(userId).getProposalToken();
        settings(2.1, 2.0);

        assertRefused(token);
    }

    @Test
    void roundingNeverCrossesTheStepCap() {
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsOf(0.53, 1.39));
        twin(1.5, 1.0); // 0.636 would round to 0.64

        assertThat(breakfast(service.getSuggestion(userId)).getProposedIsf()).isEqualTo(0.63);

        twin(0.5, 1.0); // 0.424 would round to 0.42
        assertThat(breakfast(service.getSuggestion(userId)).getProposedIsf()).isEqualTo(0.43);
    }

    @Test
    void ratioRoundingNeverCrossesTheStepCap() {
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsOf(1.9, 5.0)); // 3.8 g/U
        twin(1.0, 2.0); // 3.04 would round to 3.0

        assertThat(breakfast(service.getSuggestion(userId)).getProposedGramsPerUnit()).isEqualTo(3.1);

        twin(1.0, 0.5); // 4.56 would round to 4.6
        assertThat(breakfast(service.getSuggestion(userId)).getProposedGramsPerUnit()).isEqualTo(4.5);
    }

    @Test
    void isfProposalsSuppressedWhileBasalWrong() {
        twin(1.1, 1.0);
        when(basalService.holdsBackCoefficients(userId)).thenReturn(true);

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isFalse();
        assertThat(dto.getSuppressReason()).isEqualTo("basal_first");
        assertThat(dto.getApplyBlockedReason()).isEqualTo("basal_first");
        assertRefused(dto.getProposalToken());
        assertRefused(null);
        assertThatThrownBy(() -> service.accept(userId, true, null))
                .hasMessage("The long-acting insulin dose has to be checked first");
    }

    @Test
    void failedFitFallsBackToBasalStage() {
        twin(1.1, 1.2).setApplied(false);
        when(basalService.holdsBackCoefficients(userId)).thenReturn(true);

        assertNoProposals("basal_first");
    }

    @Test
    void anOpenVerificationIsReportedBeforeBasal() {
        twin(1.1, 1.0);
        when(basalService.holdsBackCoefficients(userId)).thenReturn(true);
        when(verificationRepository.findFirstByUserIdAndStatusIn(
                userId, List.of(Status.RUNNING, Status.AWAITING_DECISION)))
                .thenReturn(Optional.of(CoefficientVerification.builder().status(Status.RUNNING).build()));

        assertThat(service.getSuggestion(userId).getSuppressReason()).isEqualTo("verification");
    }

    @Test
    void basalFailureHoldsProposalsBackAndKeepsTheEndpoint() {
        twin(1.1, 1.0);
        when(basalService.holdsBackCoefficients(userId)).thenThrow(new IllegalArgumentException("boom"));

        assertThat(service.getSuggestion(userId).getSuppressReason()).isEqualTo("basal_first");
        assertRefused(null);
    }

    @Test
    void flagOffNeverAsksAboutBasal() {
        toggles.setTwinProposalsEnabled(false);
        twin(1.1, 1.0);

        assertThat(service.getSuggestion(userId).isShow()).isTrue();
        verifyNoInteractions(basalService);
    }

    private void assertRefused(String token) {
        assertThatThrownBy(() -> service.accept(userId, true, token)).isInstanceOf(IllegalStateException.class);
        verify(userSettingsService, never()).saveUserSettings(any(), any());
        verify(verificationRepository, never()).saveAndFlush(any());
        verify(suggestionRepository, never()).save(any());
    }

    private static void assertDropped(IsfMealWindowSuggestionDTO.WindowProposal w) {
        assertThat(w.getProposedIsf()).isNull();
        assertThat(w.isHasData()).isFalse();
        assertThat(w.getProposedGramsPerUnit()).isNull();
        assertThat(w.getProposedCsf()).isNull();
        assertThat(w.isRatioHasData()).isFalse();
    }

    private void restored(CoefficientSet previous, CoefficientSet applied) {
        when(verificationRepository.findByUserIdAndStatus(userId, Status.CLOSED_RESTORED))
                .thenReturn(List.of(CoefficientVerification.builder().userId(userId)
                        .status(Status.CLOSED_RESTORED).closedAt(LocalDateTime.now().minusDays(1))
                        .previous(previous).applied(applied).build()));
    }

    private UserSettingsDTO savedPatch() {
        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        return cap.getValue();
    }

    private static UserSettingsDTO settingsOf(double isf, double csf) {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setAllWindowIsf(isf);
        s.setCsfBreakfast(csf);
        s.setCsfLunch(csf);
        s.setCsfDinner(csf);
        s.setCsfNight(csf);
        return s;
    }

    private void settings(double isf, double csf) {
        UserSettingsDTO s = settingsOf(isf, csf);
        when(userSettingsService.getUserSettings(userId)).thenReturn(s);
        when(userSettingsService.saveUserSettings(eq(userId), any())).thenAnswer(inv -> inv.getArgument(1));
    }

    private UserDigitalTwin twin(double isfScale, double agScale) {
        UserDigitalTwin twin = UserDigitalTwin.builder().userId(userId).applied(true).fittedAt(FITTED)
                .absorptionModel(AbsorptionModel.GAMMA.name()).isfScale(isfScale).agScale(agScale).build();
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.of(twin));
        return twin;
    }

    private void evidence(LocalDateTime fittedAt) {
        rows(Arrays.stream(MealWindow.values())
                .map(w -> TwinWindowScale.builder().userId(userId).mealWindow(w).isfEvents(1).agEvents(1)
                        .fittedAt(fittedAt).build())
                .toArray(TwinWindowScale[]::new));
    }

    private TwinWindowScale events(MealWindow w, int isfEvents, int agEvents) {
        return TwinWindowScale.builder().userId(userId).mealWindow(w).isfEvents(isfEvents).agEvents(agEvents)
                .fittedAt(FITTED).build();
    }

    private void rows(TwinWindowScale... rows) {
        when(windowScaleRepository.findByUserId(userId)).thenReturn(List.of(rows));
    }

    private TwinWindowScale row(MealWindow w, Double isfScale, Double agScale, LocalDateTime fittedAt) {
        return TwinWindowScale.builder().userId(userId).mealWindow(w).isfScale(isfScale).agScale(agScale)
                .isfEvents(4).agEvents(5).fittedAt(fittedAt).build();
    }

    private static IsfMealWindowSuggestionDTO.WindowProposal window(IsfMealWindowSuggestionDTO dto, MealWindow w) {
        return dto.getWindows().stream().filter(p -> w.name().equals(p.getMealWindow())).findFirst().orElseThrow();
    }

    private static IsfMealWindowSuggestionDTO.WindowProposal breakfast(IsfMealWindowSuggestionDTO dto) {
        return window(dto, MealWindow.BREAKFAST);
    }
}
