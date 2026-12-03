package che.glucosemonitorbe.assistant.mealplan;

import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.GlucoseCalculationsResponse;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.ProspectiveNoteDTO;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.food.FoodResponseService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import che.glucosemonitorbe.service.prebolus.PreBolusContext;
import che.glucosemonitorbe.service.prebolus.PreBolusResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.IntToDoubleFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PreBolusPauseOptimizerTest {

    private static final UUID USER = UUID.randomUUID();
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 31, 13, 0);
    private static final MealMacros FAST_CARBS = new MealMacros(60, 0, 0, 0, 75.0);

    /**
     * London-school: the dashboard forecast is mocked; each candidate's curve is chosen by the
     * meal's pause, read back from the prospective notes the optimizer sends.
     */
    @Nested
    class WithMockedForecast {

        private final GlucoseCalculationsService calculations = mock(GlucoseCalculationsService.class);
        private final PreBolusResolver resolver = mock(PreBolusResolver.class);
        private final NoteRepository notes = mock(NoteRepository.class);
        private final UserService users = mock(UserService.class);
        private final FoodResponseService foods = mock(FoodResponseService.class);
        private final FeatureToggleConfig toggles = new FeatureToggleConfig();
        private PreBolusPauseOptimizer optimizer;

        @BeforeEach
        void setUp() {
            optimizer = new PreBolusPauseOptimizer(calculations, resolver, notes, users, new ObjectMapper(),
                    toggles, foods);
            User user = new User();
            user.setUsername("vlad");
            when(users.getUserById(USER)).thenReturn(user);
            when(notes.findByUserIdAndTimestampBetween(eq(USER), any(), any())).thenReturn(List.of());
            when(resolver.resolve(any(), anyList(), any())).thenReturn(Optional.empty());
        }

        /** Curve per pause; the pause is the meal note's -minutesAgo. */
        private void forecastByPause(IntFunction<List<PredictionPointDTO>> curveForPause) {
            doAnswer(inv -> {
                GlucoseCalculationsRequest req = inv.getArgument(0);
                int pause = req.getProspectiveNotes().stream()
                        .filter(n -> n.getCarbs() != null && n.getCarbs() > 0)
                        .mapToInt(n -> -n.getMinutesAgo()).findFirst().orElseThrow();
                return GlucoseCalculationsResponse.builder().predictionPath(curveForPause.apply(pause)).build();
            }).when(calculations).calculateGlucoseData(any());
        }

        /** 5-minute grid +5..+270 min: the dashboard path asked for (240 after the longest pause). */
        private List<PredictionPointDTO> path(IntToDoubleFunction glucoseAtMinute) {
            return path(270, glucoseAtMinute);
        }

        /** 5-minute grid +5..+lastMinute. */
        private List<PredictionPointDTO> path(int lastMinute, IntToDoubleFunction glucoseAtMinute) {
            List<PredictionPointDTO> out = new ArrayList<>();
            for (int m = 5; m <= lastMinute; m += 5) {
                out.add(PredictionPointDTO.builder().timestamp(NOW.plusMinutes(m))
                        .predictedGlucose(glucoseAtMinute.applyAsDouble(m)).build());
            }
            return out;
        }

        /** Level falls with the pause (the cost prefers longer), one dip at +60 min. */
        private List<PredictionPointDTO> levelWithDip(int pause, double dip) {
            double level = 8.0 - pause * 0.08;
            return path(m -> m == 60 ? dip : level);
        }


        private Optional<FoodResponseService.AppliedFood> applied(long id, String label, int meals) {
            return Optional.of(new FoodResponseService.AppliedFood(id, label, meals, null));
        }

        /** Every 5 min of pause lowers the whole post-meal level by 1 mmol/L (always above 7.8), 20 min best. */
        private PauseChoice choose(boolean switchA, boolean switchC, Optional<FoodResponseService.AppliedFood> food) {
            toggles.setTightRangeWaitScoringEnabled(switchA);
            toggles.setPersonalFoodResponseEnabled(switchC);
            when(foods.mainAppliedFood(eq(USER), any())).thenReturn(food);
            forecastByPause(p -> path(m -> 8.0 + (20 - p) * 0.2));
            return optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);
        }

        @Test
        @DisplayName("20 min is a candidate only with A and C on and an applied main food")
        void twentyMinutesOnlyWithAAndCAndAppliedMainFood() {
            assertThat(choose(true, true, applied(7L, "buckwheat", 5)).pauseMinutes()).isEqualTo(20);
            assertThat(choose(true, false, applied(7L, "buckwheat", 5)).pauseMinutes()).isLessThanOrEqualTo(15);
            assertThat(choose(false, true, applied(7L, "buckwheat", 5)).pauseMinutes()).isLessThanOrEqualTo(15);
            assertThat(choose(true, true, Optional.empty()).pauseMinutes()).isLessThanOrEqualTo(15);
        }

        @Test
        @DisplayName("the reason names the personal curve and the choice carries its food id")
        void reasonNamesThePersonalCurve() {
            PauseChoice c = choose(true, true, applied(7L, "buckwheat", 5));
            assertThat(c.reason()).endsWith(" Personal curve for buckwheat (5 meals).");
            assertThat(c.personalFoodId()).isEqualTo(7L);
        }

        @Test
        @DisplayName("without a personal curve the reason is exactly today's and no food id is set")
        void noPersonalCurveLeavesReasonUnchanged() {
            PauseChoice today = choose(false, false, applied(7L, "buckwheat", 5));
            PauseChoice none = choose(true, true, Optional.empty());
            assertThat(none.reason()).doesNotContain("Personal curve");
            assertThat(none.personalFoodId()).isNull();
            assertThat(today.reason()).doesNotContain("Personal curve");
            assertThat(today.personalFoodId()).isNull();
            assertThat(none.reason()).isEqualTo(today.reason());
        }

        @Test
        @DisplayName("a payload saved before personalFoodId existed still deserializes")
        void oldPauseChoicePayloadDeserializes() throws Exception {
            PauseChoice c = new ObjectMapper().findAndRegisterModules().readValue(
                    "{\"pauseMinutes\":10,\"curve\":[],\"peak\":8.1,\"min\":5.2,\"reason\":\"r\",\"inFlight\":false}",
                    PauseChoice.class);
            assertThat(c.pauseMinutes()).isEqualTo(10);
            assertThat(c.personalFoodId()).isNull();
        }

        @Test
        @DisplayName("never picks a pause whose forecast minimum is under 4.5, even when its cost is lowest")
        void neverPicksPauseWithMinUnder4_5() {
            // Peaks fall 0.6 per 5 min, so each longer pause is a significant gain; 15 min dips under 4.5.
            forecastByPause(p -> path(m -> m == 60 ? (p >= 15 ? 4.4 : 5.6) : 8.0 - p * 0.12));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isEqualTo(10);
            assertThat(choice.min()).isGreaterThanOrEqualTo(4.5);
        }

        @Test
        @DisplayName("lowest cost wins when every candidate stays above 4.5")
        void lowestCostWins() {
            forecastByPause(p -> levelWithDip(p, 5.6));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            // Peaks 8.0/7.6/7.2/6.8: 15 min has the lowest cost, but 10 min is within 0.5 of its peak.
            assertThat(choice.pauseMinutes()).isEqualTo(10);
            assertThat(choice.inFlight()).isFalse();
            assertThat(choice.peak()).isCloseTo(8.0 - 10 * 0.08, within(1e-9));
            assertThat(choice.min()).isCloseTo(5.6, within(1e-9));
        }

        @Test
        @DisplayName("the peak is the meal spike within 2 h after the meal, not the 4 h tail every pause shares")
        void peakIsThePostMealSpikeNotTheLateTail() {
            // Spike 9.0 at meal + 60 and a late tail of 10.0 from +200 on.
            forecastByPause(p -> path(m -> m == p + 60 ? 9.0 : m >= 200 ? 10.0 : 7.0));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isNotNull();
            assertThat(choice.peak()).isCloseTo(9.0, within(1e-9));
            assertThat(choice.reason()).endsWith(" Meal peak about 9.0, then up to 10.0 by +4 h.");
        }

        @Test
        @DisplayName("post-meal peak falls back to the whole curve when nothing lies in the window")
        void postMealPeakFallsBack() {
            List<PredictionPointDTO> curve = path(30, m -> 6.0 + m / 10.0);
            assertThat(PreBolusPauseOptimizer.postMealPeak(curve, NOW.plusMinutes(5))).isCloseTo(9.0, within(1e-9));
            assertThat(PreBolusPauseOptimizer.postMealPeak(curve, NOW.plusHours(10))).isCloseTo(9.0, within(1e-9));
            assertThat(PreBolusPauseOptimizer.postMealPeak(path(270, m -> m == 250 ? 11.0 : 6.0), NOW))
                    .isCloseTo(6.0, within(1e-9));
            // Glucose before the meal is eaten (falling from a high during the pause) is not the meal's peak.
            assertThat(PreBolusPauseOptimizer.postMealPeak(path(270, m -> m < 15 ? 12.0 : 7.5), NOW.plusMinutes(15)))
                    .isCloseTo(7.5, within(1e-9));
        }

        @Test
        @DisplayName("every candidate under 4.5: no pause, reason says why, curve is eat-now")
        void allCandidatesLow_returnsNullWithReason() {
            forecastByPause(p -> levelWithDip(p, 4.0 + p * 0.001));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isNull();
            assertThat(choice.reason()).contains("4.5");
            assertThat(choice.curve()).isEqualTo(path(240, m -> m == 60 ? 4.0 : 8.0)); // eat-now, cropped to 240
            assertThat(choice.min()).isCloseTo(4.0, within(1e-9));
        }

        @Test
        @DisplayName("a longer pause that lowers the meal peak by under 0.5 mmol/L is not worth the wait: shortest wins")
        void insignificantPeakGainPrefersShortestPause() {
            // 2026-11-27 borsch + white bread at 5.4: peaks 7.6/7.6/7.5/7.4 for 0/5/10/15 min. The cost
            // still fell with every minute (the waiting minutes near 5.5 count as good), so 15 min won.
            forecastByPause(p -> path(m -> m == p + 60 ? 7.6 - p * 0.0134 : m < p ? 5.4 : 6.0 - p * 0.02));

            PauseChoice choice = optimizer.choose(USER, NOW, 5.4, 3.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isZero();
            assertThat(choice.peak()).isCloseTo(7.6, within(1e-9));
        }

        @Test
        @DisplayName("the reason says where the forecast goes, not that it stays near 5.5")
        void reasonStatesRangeAndLanding() {
            // 2026-11-27: "A 0-min pause keeps the forecast closest to 5.5" under a curve ending at 10.6.
            forecastByPause(p -> path(m -> m == p + 60 ? 10.7 : m == p + 240 ? 10.6 : 8.0));

            PauseChoice choice = optimizer.choose(USER, NOW, 5.4, 2.0, FAST_CARBS);

            assertThat(choice.reason()).isEqualTo("Eat now. Peak about 10.7, still 10.6 at +4 h.");
        }

        @Test
        @DisplayName("a curve that peaks and comes down reads 'peak about P, back to L by +4 h'")
        void reasonSaysBackToLanding() {
            // 2026-11-29 salad card: "forecast 6.2 to 15.2, 6.2 at +4 h" read oddly.
            forecastByPause(p -> path(m -> m <= p + 60 ? 12.0 + 3.2 * (m / (double) (p + 60))
                    : 15.2 - 9.0 * Math.min(1.0, (m - p - 60) / 180.0)));

            PauseChoice choice = optimizer.choose(USER, NOW, 11.7, 6.0, FAST_CARBS);

            assertThat(choice.reason()).endsWith(". Peak about 15.2, back to 6.2 by +4 h.");
        }

        @Test
        @DisplayName("a dip clearly under the +4 h value is named")
        void reasonNamesDipAfterPeak() {
            forecastByPause(p -> path(m -> m == p + 60 ? 12.0 : m == p + 180 ? 5.0 : m >= p + 200 ? 6.0 : 8.0));

            PauseChoice choice = optimizer.choose(USER, NOW, 8.0, 4.0, FAST_CARBS);

            assertThat(choice.reason()).endsWith(". Peak about 12.0, dipping to 5.0, then 6.0 at +4 h.");
        }

        @Test
        @DisplayName("a pause that lowers the meal peak by 0.5 mmol/L or more is still suggested")
        void significantPeakGainKeepsThePause() {
            forecastByPause(p -> path(m -> m == p + 60 ? 10.0 - p * 0.1 : 7.0));

            assertThat(optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS).pauseMinutes()).isEqualTo(15);
        }

        @Test
        @DisplayName("ties go to the shorter pause")
        void tiesGoToShorterPause() {
            forecastByPause(p -> path(m -> 7.0));

            assertThat(optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS).pauseMinutes()).isZero();
        }

        @Test
        @DisplayName("forecastDose: one forecast with the dose now and the meal at now + pause, cropped to pause + 240")
        void forecastDoseSendsDoseNowMealAtPauseAndCrops() {
            when(calculations.calculateGlucoseData(any())).thenReturn(GlucoseCalculationsResponse.builder()
                    .predictionPath(path(270, m -> 6.0)).build());

            List<PredictionPointDTO> curve = optimizer.forecastDose(USER, NOW, 7.2, 5.0, FAST_CARBS, 15);

            ArgumentCaptor<GlucoseCalculationsRequest> req = ArgumentCaptor.forClass(GlucoseCalculationsRequest.class);
            verify(calculations, times(1)).calculateGlucoseData(req.capture());
            verifyNoInteractions(resolver); // no pause search, no in-flight lookup
            assertThat(req.getValue().getCurrentGlucose()).isEqualTo(7.2);
            assertThat(req.getValue().getPredictionPathMinutes()).isEqualTo(PreBolusPauseOptimizer.PATH_MINUTES);
            List<ProspectiveNoteDTO> p = req.getValue().getProspectiveNotes();
            assertThat(p).hasSize(2);
            assertThat(p.get(0).getInsulin()).isEqualTo(5.0);
            assertThat(p.get(0).getMinutesAgo()).isZero();
            assertThat(p.get(1).getCarbs()).isEqualTo(60.0);
            assertThat(p.get(1).getMinutesAgo()).isEqualTo(-15);
            assertThat(curve).hasSize(255 / 5); // +5..+255 = pause 15 + 240
            assertThat(curve.get(curve.size() - 1).getTimestamp()).isEqualTo(NOW.plusMinutes(255));
        }

        @Test
        void prospectiveMealCarriesTheBreakdown() {
            when(calculations.calculateGlucoseData(any())).thenReturn(GlucoseCalculationsResponse.builder()
                    .predictionPath(path(270, m -> 6.0)).build());
            MealMacros meal = new MealMacros(60, 0, 0, 0, 75.0, List.of(
                    NutritionSnapshot.FoodMassBreakdown.builder().label("buckwheat").foodId(7L).carbs(60).build()));

            optimizer.forecastDose(USER, NOW, 7.2, 5.0, meal, 15);

            ArgumentCaptor<GlucoseCalculationsRequest> req = ArgumentCaptor.forClass(GlucoseCalculationsRequest.class);
            verify(calculations).calculateGlucoseData(req.capture());
            assertThat(req.getValue().getProspectiveNotes().get(1).getNutritionProfileJson())
                    .contains("\"foodId\":7");
        }

        @Test
        @DisplayName("a low after now+240 but within pause+240 rejects that pause; each curve is cropped to pause+240")
        void lowAfterNowPlus240_rejectsLongPause() {
            // Cost prefers longer pauses; a dip at +250 lies inside the 10- and 15-min windows only.
            forecastByPause(p -> path(270, m -> m == 250 ? 4.0 : 8.0 - p * 0.12));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isEqualTo(5);
            assertThat(choice.curve().get(choice.curve().size() - 1).getTimestamp()).isEqualTo(NOW.plusMinutes(245));
            assertThat(choice.min()).isGreaterThanOrEqualTo(4.5);
        }

        @Test
        @DisplayName("no carbs: no pause, one forecast with the dose alone, no candidate loop")
        void noCarbs_returnsNullWithoutLoop() {
            when(calculations.calculateGlucoseData(any())).thenReturn(
                    GlucoseCalculationsResponse.builder().predictionPath(path(m -> 6.0)).build());

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 2.0, new MealMacros(0, 20, 40, 0, null));

            assertThat(choice.pauseMinutes()).isNull();
            assertThat(choice.reason()).isEqualTo("No carbs, so no pre-bolus pause.");
            assertThat(choice.inFlight()).isFalse();
            ArgumentCaptor<GlucoseCalculationsRequest> req = ArgumentCaptor.forClass(GlucoseCalculationsRequest.class);
            verify(calculations, times(1)).calculateGlucoseData(req.capture());
            assertThat(req.getValue().getProspectiveNotes()).singleElement()
                    .satisfies(n -> assertThat(n.getInsulin()).isEqualTo(2.0));
        }

        @Test
        @DisplayName("no dose and eating now is low: the reason does not claim every pause was tried")
        void noDoseLow_reasonDoesNotMentionEveryPause() {
            forecastByPause(p -> path(m -> 4.2));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isNull();
            assertThat(choice.reason()).contains("4.5").contains("4.2").doesNotContain("Every pause");
            verify(calculations, times(1)).calculateGlucoseData(any());
        }

        @Test
        @DisplayName("empty forecasts: no pause, and the reason never prints NaN")
        void emptyForecasts_reasonHasNoNaN() {
            when(calculations.calculateGlucoseData(any())).thenReturn(
                    GlucoseCalculationsResponse.builder().predictionPath(List.of()).build());

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isNull();
            assertThat(choice.inFlight()).isFalse(); // all-low/empty is not "in flight"
            assertThat(choice.reason()).contains("Every pause").doesNotContain("NaN");
        }

        @Test
        @DisplayName("pre-bolus in flight, no top-up: no pause, meal now, logged dose not added again")
        void preBolusInFlight_returnsNull() {
            when(resolver.resolve(any(), anyList(), eq(NOW))).thenReturn(Optional.of(new PreBolusContext(
                    NOW.minusMinutes(12), 5.0, 12, PreBolusContext.Source.DETECTED)));
            when(calculations.calculateGlucoseData(any())).thenReturn(
                    GlucoseCalculationsResponse.builder().predictionPath(path(m -> 7.5)).build());

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isNull();
            assertThat(choice.inFlight()).isTrue();
            assertThat(choice.reason()).containsIgnoringCase("pre-bolus");
            ArgumentCaptor<GlucoseCalculationsRequest> req = ArgumentCaptor.forClass(GlucoseCalculationsRequest.class);
            verify(calculations, times(1)).calculateGlucoseData(req.capture());
            List<ProspectiveNoteDTO> sent = req.getValue().getProspectiveNotes();
            assertThat(sent).hasSize(1);
            assertThat(sent.get(0).getInsulin()).isNull();
            assertThat(sent.get(0).getMinutesAgo()).isZero();
            assertThat(choice.curve()).isEqualTo(path(240, m -> 7.5));
        }

        @Test
        @DisplayName("pre-bolus in flight with a calculator top-up: the curve has the top-up now and the meal now")
        void preBolusInFlight_topUpDoseIsInTheCurve() {
            when(resolver.resolve(any(), anyList(), eq(NOW))).thenReturn(Optional.of(new PreBolusContext(
                    NOW.minusMinutes(12), 5.0, 12, PreBolusContext.Source.DETECTED)));
            when(calculations.calculateGlucoseData(any())).thenAnswer(inv -> {
                GlucoseCalculationsRequest r = inv.getArgument(0);
                boolean withDose = r.getProspectiveNotes().stream().anyMatch(n -> n.getInsulin() != null);
                // The top-up pulls the curve down to 4.2: shown honestly, never floor-rejected (calculator's dose).
                return GlucoseCalculationsResponse.builder()
                        .predictionPath(path(m -> withDose ? (m == 120 ? 4.2 : 7.0) : 9.0)).build();
            });

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 1.5, FAST_CARBS);

            assertThat(choice.inFlight()).isTrue();
            assertThat(choice.pauseMinutes()).isNull();
            ArgumentCaptor<GlucoseCalculationsRequest> req = ArgumentCaptor.forClass(GlucoseCalculationsRequest.class);
            verify(calculations, times(1)).calculateGlucoseData(req.capture());
            List<ProspectiveNoteDTO> sent = req.getValue().getProspectiveNotes();
            assertThat(sent).hasSize(2);
            ProspectiveNoteDTO dose = sent.stream().filter(n -> n.getInsulin() != null).findFirst().orElseThrow();
            ProspectiveNoteDTO food = sent.stream().filter(n -> n.getCarbs() != null).findFirst().orElseThrow();
            assertThat(dose.getInsulin()).isEqualTo(1.5);
            assertThat(dose.getMinutesAgo()).isZero();
            assertThat(food.getMinutesAgo()).isZero();
            assertThat(choice.min()).isCloseTo(4.2, within(1e-9));
            assertThat(choice.peak()).isCloseTo(7.0, within(1e-9));
            assertThat(choice.reason()).contains("1.5 U");
        }

        @Test
        @DisplayName("a forecast that stops before meal + 240 (EMPIRICAL ignores the asked path) rejects that pause")
        void forecastShorterThanMealPlus240_rejectsPause() {
            // EMPIRICAL-like: every path ends at +240 whatever was asked; the cost prefers longer pauses.
            forecastByPause(p -> path(240, m -> 8.0 - p * 0.08));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isZero(); // only pause 0 is checked to meal + 240
        }

        @Test
        @DisplayName("no forecast reaches meal + 240: no pause, and the reason says the forecast is too short")
        void noForecastReachesMealPlus240_reasonSaysSo() {
            forecastByPause(p -> path(200, m -> 7.0));

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.pauseMinutes()).isNull();
            assertThat(choice.reason()).contains("240 min").doesNotContain("NaN");
        }

        @Test
        @DisplayName("empty forecast: peak and min are null (never NaN) and serialise as JSON null")
        void emptyForecast_peakAndMinNull() throws Exception {
            when(calculations.calculateGlucoseData(any())).thenReturn(
                    GlucoseCalculationsResponse.builder().predictionPath(List.of()).build());

            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, 6.0, FAST_CARBS);

            assertThat(choice.peak()).isNull();
            assertThat(choice.min()).isNull();
            String json = new ObjectMapper().writeValueAsString(choice);
            assertThat(json).contains("\"peak\":null").contains("\"min\":null").doesNotContain("NaN");
        }

        @Test
        @DisplayName("each candidate: dose now, meal at now + pause with macros, user's wall time, no zone")
        void candidateRequestShape() throws Exception {
            forecastByPause(p -> path(m -> 7.0));
            MealMacros meal = new MealMacros(50, 20, 30, 6, 40.0);

            optimizer.choose(USER, NOW, 7.0, 4.5, meal);

            ArgumentCaptor<GlucoseCalculationsRequest> req = ArgumentCaptor.forClass(GlucoseCalculationsRequest.class);
            verify(calculations, times(4)).calculateGlucoseData(req.capture());
            List<Integer> pauses = new ArrayList<>();
            for (GlucoseCalculationsRequest r : req.getAllValues()) {
                assertThat(r.getUserId()).isEqualTo("vlad");
                assertThat(r.getCurrentGlucose()).isEqualTo(7.0);
                assertThat(r.getClientTimeInfo().toLocalDateTime()).isEqualTo(NOW);
                assertThat(r.getClientTimeInfo().getTimezone()).isNull();
                assertThat(r.getPredictionPathMinutes()).as("240 after the longest pause, on the 10-min grid").isEqualTo(270);
                ProspectiveNoteDTO dose = r.getProspectiveNotes().stream().filter(n -> n.getInsulin() != null).findFirst().orElseThrow();
                ProspectiveNoteDTO food = r.getProspectiveNotes().stream().filter(n -> n.getCarbs() != null).findFirst().orElseThrow();
                assertThat(dose.getInsulin()).isEqualTo(4.5);
                assertThat(dose.getMinutesAgo()).isZero();
                assertThat(food.getCarbs()).isEqualTo(50.0);
                NutritionSnapshot s = new ObjectMapper().readValue(food.getNutritionProfileJson(), NutritionSnapshot.class);
                assertThat(s.getFat()).isEqualTo(20.0);
                assertThat(s.getProtein()).isEqualTo(30.0);
                assertThat(s.getFiber()).isEqualTo(6.0);
                assertThat(s.getEstimatedGi()).isEqualTo(40.0);
                pauses.add(-food.getMinutesAgo());
            }
            assertThat(pauses).containsExactly(0, 5, 10, 15);
        }
    }

    /** The real dashboard forecast (GlucoseCalculationsService + Hovorka ODE), notes mocked empty. */
    @Nested
    class WithRealForecast {

        private RealDashboardForecast fixture;
        private PreBolusPauseOptimizer optimizer;

        @BeforeEach
        void setUp() {
            fixture = new RealDashboardForecast(USER, "vlad");
            PreBolusResolver resolver = new PreBolusResolver();
            optimizer = new PreBolusPauseOptimizer(fixture.service(), resolver, fixture.notes(), fixture.users(),
                    new ObjectMapper(), new FeatureToggleConfig(), mock(FoodResponseService.class));
        }

        @Test
        @DisplayName("60 g GI 75 at 7.0 mmol/L: the forecast asks for a real pause (10-15 min), capped at 15 min")
        void prefersLongerPauseForFastCarbs() {
            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, RealDashboardForecast.DOSE_FOR_60G, FAST_CARBS);

            // 2026-11-27: 10 min, as 15 min lowers the meal peak by under SIGNIFICANT_PEAK_GAIN more.
            assertThat(choice.pauseMinutes()).isNotNull().isBetween(10, 15);
            assertThat(choice.min()).isGreaterThanOrEqualTo(4.5);
        }

        @Test
        @DisplayName("60 g GI 35 at 7.0 mmol/L, calculator dose: a shorter pause than the same meal at GI 75, not 30")
        void slowCarbsGetShorterPauseThanFastCarbs() {
            // The calculator dose, so the slow meal is covered. Under-dosed (2.5 U ends near 8.7 and
            // still rising) every extra minute of pause is cheaper whatever the GI, and the choice
            // says nothing about absorption speed.
            double dose = RealDashboardForecast.DOSE_FOR_60G;
            PauseChoice slow = optimizer.choose(USER, NOW, 7.0, dose, new MealMacros(60, 0, 0, 0, 35.0));
            PauseChoice fast = optimizer.choose(USER, NOW, 7.0, dose, new MealMacros(60, 0, 0, 0, 75.0));

            assertThat(slow.pauseMinutes()).isNotNull().isLessThanOrEqualTo(15);
            assertThat(fast.pauseMinutes()).isNotNull().isGreaterThan(slow.pauseMinutes());
        }

        @Test
        @DisplayName("the chosen curve is the dashboard forecast for the same prospective notes")
        void curveEqualsDashboardForecastForSameProspectiveNotes() throws Exception {
            MealMacros meal = new MealMacros(60, 15, 25, 4, 75.0);
            PauseChoice choice = optimizer.choose(USER, NOW, 7.0, RealDashboardForecast.DOSE_FOR_60G, meal);
            assertThat(choice.pauseMinutes()).isNotNull();

            String json = new ObjectMapper().writeValueAsString(NutritionSnapshot.builder()
                    .totalCarbs(60.0).fat(15.0).protein(25.0).fiber(4.0).estimatedGi(75.0).build());
            List<PredictionPointDTO> direct = fixture.service().calculateGlucoseData(GlucoseCalculationsRequest.builder()
                    .userId("vlad").currentGlucose(7.0)
                    .clientTimeInfo(che.glucosemonitorbe.dto.ClientTimeInfo.builder().timestamp(NOW.toString()).build())
                    .prospectiveNotes(List.of(
                            ProspectiveNoteDTO.builder().insulin(RealDashboardForecast.DOSE_FOR_60G).minutesAgo(0).build(),
                            ProspectiveNoteDTO.builder().carbs(60.0).nutritionProfileJson(json)
                                    .minutesAgo(-choice.pauseMinutes()).build()))
                    .predictionPathMinutes(270)
                    .build()).getPredictionPath();
            LocalDateTime until = NOW.plusMinutes(choice.pauseMinutes() + 240);

            assertThat(choice.curve()).isEqualTo(direct.stream().filter(p -> !p.getTimestamp().isAfter(until)).toList());
            assertThat(direct.get(direct.size() - 1).getTimestamp()).isEqualTo(NOW.plusMinutes(270));
        }
    }

    @Nested
    @DisplayName("inverted flow: injected first, photo after")
    class UnlabeledBolus {
        private che.glucosemonitorbe.entity.Note note(int minutesAgo, double carbs, double insulin) {
            che.glucosemonitorbe.entity.Note n = new che.glucosemonitorbe.entity.Note();
            n.setTimestamp(NOW.minusMinutes(minutesAgo));
            n.setCarbs(carbs);
            n.setInsulin(insulin);
            return n;
        }

        @Test
        void recentPlainBolusIsInFlight() {
            Optional<PreBolusContext> ctx = PreBolusPauseOptimizer.unlabeledBolus(List.of(note(10, 0, 4)), NOW);
            assertThat(ctx).isPresent();
            assertThat(ctx.get().units()).isEqualTo(4.0);
            assertThat(ctx.get().elapsedMinutes()).isEqualTo(10);
        }

        @Test
        void bolusOlderThanWindowIsJustIob() {
            assertThat(PreBolusPauseOptimizer.unlabeledBolus(List.of(note(90, 0, 4)), NOW)).isEmpty();
        }

        @Test
        void bolusFollowedByMealIsNotInFlight() {
            assertThat(PreBolusPauseOptimizer.unlabeledBolus(List.of(note(20, 0, 4), note(5, 50, 0)), NOW)).isEmpty();
        }

        @Test
        void mealBolusNoteIsNotInFlight() {
            assertThat(PreBolusPauseOptimizer.unlabeledBolus(List.of(note(10, 60, 4)), NOW)).isEmpty();
        }

        /** 2026-11-26: a 1 U "Correction" 32 min before a meal was announced as that meal's pre-bolus. */
        @Test
        void correctionLabelledBolusIsNotInFlight() {
            che.glucosemonitorbe.entity.Note correction = note(32, 0, 1);
            correction.setMeal("Correction");
            assertThat(PreBolusPauseOptimizer.unlabeledBolus(List.of(correction), NOW)).isEmpty();
        }

        @Test
        void otherLabelledBolusStillCounts() {
            che.glucosemonitorbe.entity.Note bolus = note(10, 0, 3);
            bolus.setMeal("Bolus");
            assertThat(PreBolusPauseOptimizer.unlabeledBolus(List.of(bolus), NOW)).isPresent();
        }
    }
}
