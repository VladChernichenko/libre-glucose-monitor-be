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
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.repository.IsfMealWindowSuggestionRepository;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IsfMealWindowSuggestionServiceTest {

    @Mock private IsfMealWindowProfileService profileService;
    @Mock private UserSettingsService userSettingsService;
    @Mock private UserDigitalTwinRepository twinRepository;
    @Mock private IsfMealWindowSuggestionRepository suggestionRepository;
    @Mock private CarbRatioMealWindowProfileService carbRatioProfileService;
    @Mock private CoefficientVerificationRepository verificationRepository;

    @Mock private TwinWindowScaleRepository windowScaleRepository;

    private final FeatureToggleConfig toggles = new FeatureToggleConfig();

    private IsfMealWindowSuggestionService service;
    private final UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new IsfMealWindowSuggestionService(
                profileService, userSettingsService, twinRepository, suggestionRepository,
                carbRatioProfileService, toggles, verificationRepository,
                new TwinProposalSource(twinRepository, windowScaleRepository, toggles),
                mock(BasalSuggestionService.class));
        stubRatios(null, null, null, null);
    }

    @Test
    @DisplayName("show=true when twin fitted, 2+ windows with data, material delta, cadence clear")
    void show_whenReady() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", 2.1, true),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isTrue();
        assertThat(dto.getSuppressReason()).isNull();
        assertThat(dto.getCadenceDays()).isEqualTo(3);
    }

    @Test
    @DisplayName("suppress when twin never fitted")
    void suppress_twinNotReady() {
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.empty());
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", 2.1, true),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isFalse();
        assertThat(dto.getSuppressReason()).isEqualTo("twin_not_ready");
    }

    @Test
    @DisplayName("suppress within 3-day cadence after dismiss")
    void suppress_cadence() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", 2.1, true),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.of(
                IsfMealWindowSuggestion.builder()
                        .userId(userId)
                        .lastDismissedAt(LocalDateTime.now().minusDays(1))
                        .build()));

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isFalse();
        assertThat(dto.getSuppressReason()).isEqualTo("cadence");
        assertThat(dto.getNextEligibleAt()).isNotNull();
    }

    @Test
    @DisplayName("accept writes proposed ISF into settings and records timestamp")
    void accept_persistsSettings() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", 2.1, true),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
        when(suggestionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.accept(userId, false, null);

        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(2.8);
        assertThat(cap.getValue().getIsfLunch()).isEqualTo(2.1);

        ArgumentCaptor<IsfMealWindowSuggestion> row = ArgumentCaptor.forClass(IsfMealWindowSuggestion.class);
        verify(suggestionRepository).save(row.capture());
        assertThat(row.getValue().getLastAcceptedAt()).isNotNull();
    }

    private void stubRatios(Double breakfast, Double lunch, Double dinner, Double night) {
        lenient().when(carbRatioProfileService.getProfile(userId)).thenReturn(List.of(
                new CarbRatioWindowEstimate(MealWindow.BREAKFAST, breakfast, breakfast == null ? 0 : 6),
                new CarbRatioWindowEstimate(MealWindow.LUNCH, lunch, lunch == null ? 0 : 6),
                new CarbRatioWindowEstimate(MealWindow.DINNER, dinner, dinner == null ? 0 : 6),
                new CarbRatioWindowEstimate(MealWindow.NIGHT, night, night == null ? 0 : 6)));
    }

    private static IsfMealWindowSuggestionDTO.WindowProposal breakfast(IsfMealWindowSuggestionDTO dto) {
        return dto.getWindows().stream().filter(w -> "BREAKFAST".equals(w.getMealWindow())).findFirst().orElseThrow();
    }

    private void stubNoIsfData() {
        stubProfile(window("BREAKFAST", null, false), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
    }

    @Test
    void ratioLine_cappedAtTwentyPercent() {
        stubTwinFitted();
        stubNoIsfData();
        stubSettings(2.5, 10.0);
        stubRatios(6.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        var b = breakfast(dto);
        assertThat(b.getCurrentGramsPerUnit()).isEqualTo(10.0);
        assertThat(b.getProposedGramsPerUnit()).isEqualTo(8.0);
        assertThat(b.isRatioHasData()).isTrue();
        assertThat(b.getRatioSamples()).isEqualTo(6);
        assertThat(dto.isShow()).isTrue();
    }

    @Test
    void ratioLine_roundedToOneDecimal_andSmallChangeNotMaterial() {
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.empty());
        stubNoIsfData();
        stubSettings(2.5, 10.0);
        stubRatios(9.27, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(breakfast(dto).getProposedGramsPerUnit()).isEqualTo(9.3);
        assertThat(dto.isShow()).isFalse();
        assertThat(dto.getSuppressReason()).isEqualTo("twin_not_ready");
    }

    @Test
    void ratioLine_usesTheWindowOverrideAsCurrent() {
        stubTwinFitted();
        stubNoIsfData();
        UserSettingsDTO s = settingsWith(10.0);
        s.setCsfFromRatio(MealWindow.BREAKFAST, 8.0);
        when(userSettingsService.getUserSettings(userId)).thenReturn(s);
        stubRatios(7.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getCurrentGramsPerUnit()).isEqualTo(8.0);
        assertThat(b.getProposedGramsPerUnit()).isEqualTo(7.0);
    }

    @Test
    void ratioLine_withoutCurrentRatio_isUncappedAndMaterial() {
        stubTwinFitted();
        stubNoIsfData();
        stubSettings(2.5, null);
        stubRatios(14.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(breakfast(dto).getProposedGramsPerUnit()).isEqualTo(14.0);
        assertThat(dto.isShow()).isTrue();
    }

    @Test
    void show_whenOnlyARatioLineIsMaterial_evenIfTwinNotReady() {
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.empty());
        stubNoIsfData();
        stubSettings(2.5, 10.0);
        stubRatios(8.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isTrue();
        assertThat(dto.getWindows()).allSatisfy(w -> assertThat(w.getProposedIsf()).isNull());
    }

    @Test
    void accept_withRatios_appliesIsfAndRatios() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        stubRatios(8.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
        when(suggestionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.accept(userId, true, null);

        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(2.8);
        assertThat(cap.getValue().getGramsPerUnitBreakfast()).isEqualTo(8.0);
    }

    @Test
    void accept_withoutRatios_appliesIsfOnly() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        stubRatios(8.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
        when(suggestionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.accept(userId, false, null);

        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(2.8);
        // The coefficient is kept, so the calculated ratio moves with the ISF: 10 * 2.8 / 2.5.
        assertThat(cap.getValue().getGramsPerUnitBreakfast()).isCloseTo(11.2, org.assertj.core.api.Assertions.within(1e-9));
    }

    @Test
    void accept_twinNotReady_withRatios_appliesRatiosOnly() {
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.empty());
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        UserSettingsDTO s = settingsWith(10.0);
        s.setIsfBreakfast(2.4);
        when(userSettingsService.getUserSettings(userId)).thenReturn(s);
        stubRatios(8.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
        when(suggestionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.accept(userId, true, null);

        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(2.4);
        assertThat(cap.getValue().getGramsPerUnitBreakfast()).isEqualTo(8.0);
    }

    @Test
    void accept_nothingToApply_throws() {
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.empty());
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        stubRatios(8.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.accept(userId, false, null)).isInstanceOf(IllegalStateException.class);
        verify(userSettingsService, never()).saveUserSettings(any(), any());
    }

    private UserSettingsDTO settingsIsfCsf(double isf, double ratio) {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setAllWindowIsf(isf);
        che.glucosemonitorbe.dto.TestWindowRatios.setAll(s, ratio);
        s.setCarbHalfLife(45);
        s.setMaxCOBDuration(240);
        return s;
    }

    @Test
    void proposalCarriesCoefficient() {
        stubTwinFitted();
        stubNoIsfData();
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(1.0, 5.0));
        stubRatios(5.5, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedGramsPerUnit()).isEqualTo(5.5);
        assertThat(b.getProposedCsf()).isEqualTo(1.82);
        assertThat(b.getCurrentCsf()).isEqualTo(2.0);
    }

    @Test
    void acceptWithRatiosWritesCoefficientAgainstProposedIsf() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 1.2, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(1.0, 5.0));
        stubRatios(6.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
        when(suggestionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.accept(userId, true, null);

        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(1.2);
        assertThat(cap.getValue().getCsfBreakfast()).isCloseTo(2.0, org.assertj.core.api.Assertions.within(1e-9));
        assertThat(cap.getValue().getWindowGramsPerUnit(MealWindow.BREAKFAST))
                .isCloseTo(6.0, org.assertj.core.api.Assertions.within(1e-9));
    }

    @Test
    void acceptWithoutRatiosKeepsCoefficient() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 1.2, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(1.0, 5.0));
        stubRatios(6.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
        when(suggestionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.accept(userId, false, null);

        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(1.2);
        assertThat(cap.getValue().getCsfBreakfast()).isEqualTo(2.0);
        assertThat(cap.getValue().getCsfLunch()).isEqualTo(2.0);
    }

    @Test
    void ratioProposalWithOutOfRangeCoefficientIsDropped() {
        stubTwinFitted();
        stubNoIsfData();
        stubSettings(0.5, null);   // no current ratio: the learned 30 g/U is uncapped -> CSF 0.17
        stubRatios(30.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedCsf()).isNull();
        assertThat(b.getProposedGramsPerUnit()).isNull();
        assertThat(b.isRatioHasData()).isFalse();
    }

    @Test
    void outOfRangeCoefficientIsNotWrittenOnAccept() {
        stubTwinFitted();
        stubNoIsfData();
        stubSettings(0.5, null);
        stubRatios(30.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.accept(userId, true, null)).isInstanceOf(IllegalStateException.class);
        verify(userSettingsService, never()).saveUserSettings(any(), any());
    }

    @Test
    void isfOnlyProposalReportsImpliedRatio() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 1.2, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(1.0, 5.0));
        stubRatios(null, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isEqualTo(1.2);
        assertThat(b.getImpliedGramsPerUnit()).isEqualTo(6.0);
    }

    @Test
    void isfProposalLeavingRatioEnvelopeIsDropped() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 7.0, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(1.0, 5.0));
        stubRatios(null, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isNull();
        assertThat(b.isHasData()).isFalse();
        assertThat(b.getImpliedGramsPerUnit()).isEqualTo(5.0);
        assertThatThrownBy(() -> service.accept(userId, false, null)).isInstanceOf(IllegalStateException.class);
        verify(userSettingsService, never()).saveUserSettings(any(), any());
    }

    @Test
    void acceptStoresPreviousAndAppliedSets() {
        stubAcceptable();
        UserSettingsDTO current = settingsIsfCsf(2.5, 10.0);
        current.setIsfDinner(2.4);
        when(userSettingsService.getUserSettings(userId)).thenReturn(current);
        stubSaveMergesOver(current);

        service.accept(userId, false, null);

        ArgumentCaptor<CoefficientVerification> cap = ArgumentCaptor.forClass(CoefficientVerification.class);
        verify(verificationRepository).saveAndFlush(cap.capture());
        CoefficientVerification v = cap.getValue();
        assertThat(v.getUserId()).isEqualTo(userId);
        assertThat(v.getStatus()).isEqualTo(Status.RUNNING);
        assertThat(v.getVerifiedUntil()).isEqualTo(v.getAcceptedAt().plusDays(3));
        assertThat(v.getPrevious()).isEqualTo(CoefficientSet.of(current));
        assertThat(v.getApplied().isfBreakfast()).isEqualTo(2.8);
        // A window without a proposal keeps its real value.
        assertThat(v.getApplied().isfDinner()).isEqualTo(2.4);
        assertThat(v.getApplied().csfNight()).isEqualTo(current.getCsfNight());

        var order = inOrder(userSettingsService, verificationRepository);
        order.verify(userSettingsService).saveUserSettings(eq(userId), any());
        order.verify(verificationRepository).saveAndFlush(any());
    }

    /** The learned value equals the stored one, so the "accepted" set is the one already in use. */
    private void stubProposalEqualToCurrent() {
        stubAcceptable();
        UserSettingsDTO current = settingsIsfCsf(2.5, 10.0);
        current.setIsfBreakfast(2.804);
        when(userSettingsService.getUserSettings(userId)).thenReturn(current);
    }

    @Test
    void acceptThatChangesNothingIsRefusedAndWritesNothing() {
        stubProposalEqualToCurrent();

        assertThatThrownBy(() -> service.accept(userId, false, null))
                .isInstanceOf(IllegalStateException.class).hasMessage("Nothing to apply");

        verify(userSettingsService, never()).saveUserSettings(any(), any());
        verify(verificationRepository, never()).saveAndFlush(any());
        verify(suggestionRepository, never()).save(any());
    }

    @Test
    void flagOffStillSavesAnAcceptThatChangesNothing() {
        stubProposalEqualToCurrent();
        toggles.setCoefficientVerificationEnabled(false);

        service.accept(userId, false, null);

        verify(userSettingsService).saveUserSettings(eq(userId), any());
        verify(suggestionRepository).save(any());
    }

    @Test
    void acceptWhileRunningThrows() {
        assertAcceptBlockedBy(Status.RUNNING);
    }

    @Test
    void acceptWhileAwaitingDecisionThrows() {
        assertAcceptBlockedBy(Status.AWAITING_DECISION);
    }

    private void assertAcceptBlockedBy(Status status) {
        toggles.setCoefficientVerificationEnabled(true);
        stubOpenVerification(status);
        stubForBlockedAccept();

        assertThatThrownBy(() -> service.accept(userId, false, null)).isInstanceOf(IllegalStateException.class);

        verify(userSettingsService, never()).saveUserSettings(any(), any());
        verify(verificationRepository, never()).saveAndFlush(any());
        verify(suggestionRepository, never()).save(any());
    }

    @Test
    void concurrentSecondAcceptEndsAsBlocked() {
        stubAcceptable();
        UserSettingsDTO current = settingsIsfCsf(2.5, 10.0);
        when(userSettingsService.getUserSettings(userId)).thenReturn(current);
        stubSaveMergesOver(current);
        when(verificationRepository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException(
                "duplicate key value violates unique constraint \"uq_coefficient_verifications_one_open\""));

        // An unchecked exception leaving accept() rolls the whole transaction back, settings included.
        assertThatThrownBy(() -> service.accept(userId, false, null)).isInstanceOf(IllegalStateException.class);
        verify(suggestionRepository, never()).save(any());
    }

    @Test
    void otherIntegrityViolationIsNotReportedAsBlocked() {
        stubAcceptable();
        UserSettingsDTO current = settingsIsfCsf(2.5, 10.0);
        when(userSettingsService.getUserSettings(userId)).thenReturn(current);
        stubSaveMergesOver(current);
        when(verificationRepository.saveAndFlush(any()))
                .thenThrow(new DataIntegrityViolationException("violates check constraint"));

        assertThatThrownBy(() -> service.accept(userId, false, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void suggestionWhileRunningIsHiddenAndBlocked() {
        assertSuggestionBlockedBy(Status.RUNNING, "verification");
    }

    @Test
    void suggestionWhileAwaitingDecisionIsHiddenAndBlocked() {
        assertSuggestionBlockedBy(Status.AWAITING_DECISION, "decision");
    }

    private void assertSuggestionBlockedBy(Status status, String reason) {
        stubAcceptable();
        toggles.setCoefficientVerificationEnabled(true);
        stubOpenVerification(status);
        stubSettings(2.5, 10.0);

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.isShow()).isFalse();
        assertThat(dto.getSuppressReason()).isEqualTo(reason);
        assertThat(dto.getApplyBlockedReason()).isEqualTo(reason);
        assertThat(breakfast(dto).getProposedIsf()).isEqualTo(2.8);
        assertThat(breakfast(dto).getCurrentIsf()).isEqualTo(2.5);
    }

    @Test
    void isfProposalMovesAtMostTwentyPercent() {
        toggles.setCoefficientVerificationEnabled(true);
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 3.0, true), window("LUNCH", 1.0, true),
                window("DINNER", 2.2, true), window("NIGHT", null, false));
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(2.0, 5.0));
        stubRatios(5.0, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        IsfMealWindowSuggestionDTO dto = service.getSuggestion(userId);

        assertThat(dto.getWindows()).extracting(IsfMealWindowSuggestionDTO.WindowProposal::getProposedIsf)
                .containsExactly(2.4, 1.6, 2.2, null);
        // The coefficient is priced against the capped ISF: 10 * 2.4 / 5.
        assertThat(breakfast(dto).getProposedCsf()).isEqualTo(4.8);
        assertThat(dto.getApplyBlockedReason()).isNull();
        assertThat(dto.isShow()).isTrue();
    }

    @Test
    void flagOffKeepsAcceptAsToday() {
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 4.0, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        stubSettings(2.5, 10.0);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());

        service.accept(userId, false, null);

        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(4.0);
        verify(suggestionRepository).save(any());
        verifyNoInteractions(verificationRepository);
    }

    /** Breakfast accepted and then restored; before the accept it was ISF 2.5, CSF 2.5 (10 g/U). */
    private void stubRestored(Double appliedIsf, Double appliedCsf, int closedDaysAgo) {
        stubRestored(2.5, 2.5, appliedIsf, appliedCsf, closedDaysAgo);
    }

    private void stubRestored(Double previousIsf, Double previousCsf, Double appliedIsf, Double appliedCsf,
                              int closedDaysAgo) {
        when(verificationRepository.findByUserIdAndStatus(userId, Status.CLOSED_RESTORED))
                .thenReturn(List.of(CoefficientVerification.builder().userId(userId)
                        .status(Status.CLOSED_RESTORED)
                        .closedAt(LocalDateTime.now().minusDays(closedDaysAgo).plusMinutes(1))
                        .previous(new CoefficientSet(previousIsf, null, null, null, previousCsf, null, null, null))
                        .applied(new CoefficientSet(appliedIsf, null, null, null, appliedCsf, null, null, null))
                        .build()));
    }

    private void stubForRejection(double learnedIsf, Double learnedRatio) {
        toggles.setCoefficientVerificationEnabled(true);
        stubTwinFitted();
        stubProfile(window("BREAKFAST", learnedIsf, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(2.5, 10.0));
        stubRatios(learnedRatio, null, null, null);
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
    }

    @Test
    void rejectedValuesNotProposedForSevenDays() {
        stubForRejection(2.8, null);
        stubRestored(2.9, null, 7);

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isNull();
        assertThat(b.isHasData()).isFalse();
        assertThatThrownBy(() -> service.accept(userId, false, null)).isInstanceOf(IllegalStateException.class);
        verify(userSettingsService, never()).saveUserSettings(any(), any());
    }

    @Test
    void rejectedValueIsProposedAgainOnTheEighthDay() {
        stubForRejection(2.8, null);
        stubRestored(2.8, null, 8);

        assertThat(breakfast(service.getSuggestion(userId)).getProposedIsf()).isEqualTo(2.8);
    }

    @Test
    void valueFarFromTheRejectedOneIsProposed() {
        stubForRejection(2.8, null);
        stubRestored(2.95 + 0.01, null, 1);

        assertThat(breakfast(service.getSuggestion(userId)).getProposedIsf()).isEqualTo(2.8);
    }

    @Test
    void droppedIsfProposalDoesNotPriceTheCoefficient() {
        stubForRejection(2.8, 8.0);
        // Rejected ratio 10 * 2.8 / 7 = 4 g/U is far from the proposed 8, so the ratio stays.
        stubRestored(2.8, 7.0, 1);
        when(suggestionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var b = breakfast(service.getSuggestion(userId));
        assertThat(b.getProposedIsf()).isNull();
        assertThat(b.getProposedGramsPerUnit()).isEqualTo(8.0);
        // Priced against the current ISF: 10 * 2.5 / 8.
        assertThat(b.getProposedCsf()).isEqualTo(3.13);

        stubSaveMergesOver(settingsIsfCsf(2.5, 10.0));
        service.accept(userId, true, null);
        ArgumentCaptor<UserSettingsDTO> cap = ArgumentCaptor.forClass(UserSettingsDTO.class);
        verify(userSettingsService).saveUserSettings(eq(userId), cap.capture());
        assertThat(cap.getValue().getIsfBreakfast()).isEqualTo(2.5);
    }

    @Test
    void ratioWithinTenPercentOfTheRejectedOneIsDropped() {
        stubForRejection(2.8, 8.0);
        // Rejected ratio 10 * 3.5 / 4 = 8.75 g/U; the rejected ISF 3.5 is far from the proposed 2.8.
        stubRestored(3.5, 4.0, 1);

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedGramsPerUnit()).isNull();
        assertThat(b.getProposedCsf()).isNull();
        assertThat(b.isRatioHasData()).isFalse();
        assertThat(b.getProposedIsf()).isEqualTo(2.8);
    }

    @Test
    void rejectedRatioOfAWindowWithoutAnIsfUsesTheBaseIsf() {
        stubForRejection(2.8, 8.0);
        // 10 * 2.5 / 3.0 = 8.3 g/U.
        stubRestored(null, 3.0, 1);

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedGramsPerUnit()).isNull();
        assertThat(b.getProposedIsf()).isEqualTo(2.8);
    }

    @Test
    void untouchedWindowRejectsNothing() {
        stubForRejection(2.6, 9.0);
        stubRestored(2.5, 2.5, 2.5, 2.5, 1);

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isEqualTo(2.6);
        assertThat(b.getProposedGramsPerUnit()).isEqualTo(9.0);
        // 10 * 2.6 / 9.
        assertThat(b.getProposedCsf()).isEqualTo(2.89);
    }

    @Test
    void windowNullInBothSetsIsUnchanged() {
        stubForRejection(2.6, 9.0);
        stubRestored(null, 2.5, null, 2.5, 1);

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedIsf()).isEqualTo(2.6);
        assertThat(b.getProposedGramsPerUnit()).isEqualTo(9.0);
    }

    @Test
    void repricedCoefficientAtAConstantRatioDoesNotRejectTheRatio() {
        stubForRejection(2.4, 9.0);
        // ISF 2.5 -> 3.0 with CSF 2.5 -> 3.0: still 10 g/U.
        stubRestored(2.5, 2.5, 3.0, 3.0, 1);

        var b = breakfast(service.getSuggestion(userId));

        assertThat(b.getProposedGramsPerUnit()).isEqualTo(9.0);
        assertThat(b.getProposedCsf()).isEqualTo(2.67);
    }

    @Test
    void isfExactlyTheMarginFromTheRejectedOneIsProposed() {
        stubForRejection(2.8, null);
        stubRestored(2.65, null, 1);

        assertThat(breakfast(service.getSuggestion(userId)).getProposedIsf()).isEqualTo(2.8);
    }

    @Test
    void isfJustInsideTheMarginIsDropped() {
        stubForRejection(2.8, null);
        stubRestored(2.66, null, 1);

        assertThat(breakfast(service.getSuggestion(userId)).getProposedIsf()).isNull();
    }

    @Test
    void ratioExactlyTenPercentFromTheRejectedOneIsProposed() {
        stubForRejection(2.8, 7.2);
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(2.5, 8.0));
        // Rejected ratio 10 * 2.8 / 3.5 = 8 g/U.
        stubRestored(2.8, 3.5, 1);

        assertThat(breakfast(service.getSuggestion(userId)).getProposedGramsPerUnit()).isEqualTo(7.2);
    }

    @Test
    void ratioJustInsideTenPercentIsDropped() {
        stubForRejection(2.8, 7.3);
        when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(2.5, 8.0));
        stubRestored(2.8, 3.5, 1);

        assertThat(breakfast(service.getSuggestion(userId)).getProposedGramsPerUnit()).isNull();
    }

    private void stubAcceptable() {
        toggles.setCoefficientVerificationEnabled(true);
        stubTwinFitted();
        stubProfile(window("BREAKFAST", 2.8, true), window("LUNCH", null, false),
                window("DINNER", null, false), window("NIGHT", null, false));
        when(suggestionRepository.findById(userId)).thenReturn(Optional.empty());
    }

    /** A blocked accept may stop before reading anything, so these stubs are lenient. */
    private void stubForBlockedAccept() {
        lenient().when(twinRepository.findByUserId(userId)).thenReturn(Optional.empty());
        lenient().when(userSettingsService.getUserSettings(userId)).thenReturn(settingsIsfCsf(2.5, 10.0));
    }

    private void stubOpenVerification(Status status) {
        when(verificationRepository.findFirstByUserIdAndStatusIn(
                userId, List.of(Status.RUNNING, Status.AWAITING_DECISION)))
                .thenReturn(Optional.of(CoefficientVerification.builder().userId(userId).status(status).build()));
    }

    private void stubSaveMergesOver(UserSettingsDTO current) {
        when(userSettingsService.saveUserSettings(eq(userId), any())).thenAnswer(inv -> {
            UserSettingsDTO patch = inv.getArgument(1);
            UserSettingsDTO saved = CoefficientSet.of(current).applyTo(current);
            if (patch.getIsfBreakfast() != null) saved.setIsfBreakfast(patch.getIsfBreakfast());
            return saved;
        });
    }

    private UserSettingsDTO settingsWith(Double gramsPerUnit) {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setAllWindowIsf(2.5);
        che.glucosemonitorbe.dto.TestWindowRatios.setAll(s, gramsPerUnit);
        s.setCarbHalfLife(45);
        s.setMaxCOBDuration(240);
        return s;
    }

    private void stubTwinFitted() {
        when(twinRepository.findByUserId(userId)).thenReturn(Optional.of(
                UserDigitalTwin.builder()
                        .userId(userId)
                        .fittedAt(LocalDateTime.now().minusDays(1))
                        .applied(true)
                        .trainSamples(300)
                        .build()));
    }

    private void stubSettings(double isf, Double gramsPerUnit) {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setAllWindowIsf(isf);
        che.glucosemonitorbe.dto.TestWindowRatios.setAll(s, gramsPerUnit);
        s.setCarbHalfLife(45);
        s.setMaxCOBDuration(240);
        when(userSettingsService.getUserSettings(userId)).thenReturn(s);
    }

    private void stubProfile(IsfMealWindowDTO... windows) {
        when(profileService.getProfile(userId)).thenReturn(IsfMealWindowProfileResponse.builder()
                .windows(List.of(windows))
                .historyDays(14)
                .minWeightedSamples(7.0)
                .build());
    }

    private static IsfMealWindowDTO window(String name, Double isf, boolean hasData) {
        return IsfMealWindowDTO.builder()
                .mealWindow(name)
                .isfMmolPerU(isf)
                .hasData(hasData)
                .weightedSamples(hasData ? 8.0 : 0.0)
                .rawSampleCount(hasData ? 10 : 0)
                .build();
    }
}
