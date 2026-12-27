package che.glucosemonitorbe.assistant.chat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.and;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import che.glucosemonitorbe.ai.LlmGatewayService;
import che.glucosemonitorbe.ai.NumberGuard;
import che.glucosemonitorbe.assistant.mealplan.HistoryBanner;
import che.glucosemonitorbe.assistant.mealplan.HistoryBannerService;
import che.glucosemonitorbe.assistant.mealplan.HistoryDose;
import che.glucosemonitorbe.assistant.mealplan.MealActionService;
import che.glucosemonitorbe.assistant.mealplan.MealMacros;
import che.glucosemonitorbe.assistant.mealplan.MealNutritionResolver;
import che.glucosemonitorbe.assistant.mealplan.MealPlan;
import che.glucosemonitorbe.assistant.mealplan.MealPlanService;
import che.glucosemonitorbe.assistant.mealplan.NutritionRange;
import che.glucosemonitorbe.assistant.mealplan.PauseChoice;
import che.glucosemonitorbe.repository.AiAnalysisTraceRepository;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MealPrepFlowTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 30, 12, 0);
    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final ChatMessageRepository repository = mock(ChatMessageRepository.class);
    private final MealNutritionResolver nutrition = mock(MealNutritionResolver.class);
    private final MealPlanService planService = mock(MealPlanService.class);
    private final MealActionService actions = mock(MealActionService.class);
    private final FactsService facts = mock(FactsService.class);
    private final EpisodeRetrieval retrieval = mock(EpisodeRetrieval.class);
    private final LlmGatewayService llm = mock(LlmGatewayService.class);
    private final AiAnalysisTraceRepository traces = mock(AiAnalysisTraceRepository.class);
    private final HistoryBannerService banners = mock(HistoryBannerService.class);
    private final UUID user = UUID.randomUUID();
    private final List<AssistantEvent> events = new ArrayList<>();
    private MealPrepFlow flow;
    private ChatMessage userMessage;

    @BeforeEach
    void setUp() {
        when(repository.save(any(ChatMessage.class))).thenAnswer(i -> {
            ChatMessage m = i.getArgument(0);
            if (m.getId() == null) m.setId(UUID.randomUUID());
            return m;
        });
        ChatHistoryService history = new ChatHistoryService(repository, objectMapper);
        flow = new MealPrepFlow(history, nutrition, planService, actions, objectMapper, facts, retrieval,
                new GuardedReplyService(llm, traces, objectMapper), banners);
        userMessage = history.appendUser(user, "40 g rye bread", null, Instant.now());
        when(nutrition.resolve(any(), any(), any(), any(), anyList(), any()))
                .thenReturn(Optional.of(NutritionSnapshot.builder().totalCarbs(40.0).build()));
        when(planService.plan(eq(user), any(), eq(NOW))).thenReturn(new MealPlan(
                new NutritionRange(36, 40, 44), new NutritionRange(2, 2, 2), new NutritionRange(5, 5, 5),
                new NutritionRange(4, 4, 4), null, null, 4.0, null,
                new PauseChoice(15, List.of(), 10.37, 5.6, "peak stays lower"), false));
        when(facts.state(user, NOW, ZONE)).thenReturn(FactsPayload.State.builder().glucose(7.1).iob(0.5).cob(0.0).build());
    }

    private void llmSays(String text) {
        when(llm.streamPromptReply(anyString(), anyString(), any())).thenAnswer(i -> {
            Consumer<String> c = i.getArgument(2);
            c.accept(text);
            return LlmGatewayService.GatewayResult.builder().modelId("m").rawOutput(text).build();
        });
    }

    @Test
    void planThenEpisodesThenGuardedExplanation() {
        FactsPayload.EpisodeFacts ep = FactsPayload.EpisodeFacts.builder().id("e1").kind("MEAL")
                .at("2026-10-20T12:10").text("rye bread 40 g").peak(9.8).build();
        when(retrieval.forPlan(eq(user), eq("rye bread 40 g"), any(), eq(NOW), eq(7.1), eq(0.5))).thenReturn(List.of(ep));
        llmSays("4 U with a 15 min pause; last time you peaked at 9.8.");

        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);

        assertEquals(List.of(AssistantEvent.Plan.class, AssistantEvent.Episodes.class, AssistantEvent.Token.class,
                AssistantEvent.Done.class), events.stream().map(Object::getClass).toList());
        assertEquals(List.of(ep), ((AssistantEvent.Episodes) events.get(1)).episodes());
        assertEquals("4 U with a 15 min pause; last time you peaked at 9.8.", ((AssistantEvent.Token) events.get(2)).text());
        verify(llm).streamPromptReply(contains("\"forecastPeak\":10.4"), eq("en"), any());
    }

    @Test
    void explanationIsToldHowOftenTheForecastHits() {
        when(facts.forecastAccuracy(user)).thenReturn(new FactsPayload.ForecastAccuracy(43, 30, 70, 14));
        llmSays("4 U with a 15 min pause.");

        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);

        verify(llm).streamPromptReply(contains("\"forecastAccuracy\":{\"percent\":43"), eq("en"), any());
    }

    @Test
    void whileTheTwinIsLearning_theExplanationGetsNoForecastPeakOrLowest() {
        // 2026-12-26: a new user was told "expect a peak around 12.0" before the app knew them.
        when(facts.forecastAccuracy(user)).thenReturn(new FactsPayload.ForecastAccuracy(null, 2, 2, 14));
        llmSays("4 U with a 15 min pause.");

        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);

        verify(llm).streamPromptReply(and(org.mockito.AdditionalMatchers.not(contains("\"forecastPeak\"")),
                and(org.mockito.AdditionalMatchers.not(contains("\"forecastLowest\"")),
                        contains("\"doseUnits\""))), eq("en"), any());
    }

    @Test
    void closedStreamAtEpisodesSkipsTheLlmButStillFinishesTheReply() {
        when(retrieval.forPlan(any(), any(), any(), any(), any(), anyDouble())).thenReturn(List.of(
                FactsPayload.EpisodeFacts.builder().id("e1").kind("MEAL").build()));
        Consumer<AssistantEvent> closing = e -> {
            if (e instanceof AssistantEvent.Episodes) throw new java.io.UncheckedIOException(new java.io.IOException("gone"));
            events.add(e);
        };

        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", closing);

        verifyNoInteractions(llm);
        verify(repository).updateReplyText(any(), eq(""), isNull(), anyLong());
        assertEquals(List.of(AssistantEvent.Plan.class, AssistantEvent.Done.class),
                events.stream().map(Object::getClass).toList());
    }

    @Test
    void inventedNumberInExplanationFallsBackToPlanTemplate() {
        llmSays("Take 3 U."); // 7 would pass: within ±0.5 of glucose 7.1

        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);

        verify(llm, times(2)).streamPromptReply(anyString(), eq("en"), any());
        assertEquals(List.of(AssistantEvent.Plan.class, AssistantEvent.Token.class, AssistantEvent.Done.class),
                events.stream().map(Object::getClass).toList());
        String text = ((AssistantEvent.Token) events.get(1)).text();
        assertEquals("The model suggests 4 U; forecast peak 10.4, lowest 5.6 mmol/L. "
                + "40 g total. Carbs 40 g, fat 2 g, protein 5 g, fiber 4 g.", text);
        assertTrue(NumberGuard.check(text, FactsPayload.builder()
                .plan(FactsService.plan(new MealPlan(new NutritionRange(36, 40, 44), new NutritionRange(2, 2, 2),
                        new NutritionRange(5, 5, 5), new NutritionRange(4, 4, 4), null, null, 4.0, null,
                        new PauseChoice(15, List.of(), 10.37, 5.6, "x"), false), "rye bread 40 g")).build()).ok());
        verify(repository).updateReplyText(any(), eq(text), eq("m"), anyLong());
    }

    @Test
    void historyBannerIsEmittedRightAfterThePlanAndPersistedOnThePlanMessage() throws Exception {
        HistoryDose hd = new HistoryDose(5.0, 4.0, 25.0, List.of(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID()), null);
        MealPlan withHistory = new MealPlan(new NutritionRange(36, 40, 44), new NutritionRange(2, 2, 2),
                new NutritionRange(5, 5, 5), new NutritionRange(4, 4, 4), null, null, 4.0, null,
                new PauseChoice(15, List.of(), 10.37, 5.6, "peak stays lower"), false, hd);
        when(planService.plan(eq(user), any(), eq(NOW))).thenReturn(withHistory);
        HistoryBanner banner = new HistoryBanner(4.0, 5.0, 25.0, 15,
                new HistoryBanner.EpisodesLine(3, hd.episodeIds(), 4.0, 11.9, 13.3, 9.4), null,
                List.of(), 5.6, 10.37, List.of(), 4.8, 9.1, "OK");
        when(banners.build(user, withHistory, new MealMacros(40, 2, 5, 4, null), NOW)).thenReturn(Optional.of(banner));
        llmSays("4 U with a 15 min pause.");

        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);

        assertEquals(List.of(AssistantEvent.Plan.class, AssistantEvent.Banner.class, AssistantEvent.Token.class,
                AssistantEvent.Done.class), events.stream().map(Object::getClass).toList());
        AssistantEvent.Plan plan = (AssistantEvent.Plan) events.get(0);
        AssistantEvent.Banner b = (AssistantEvent.Banner) events.get(1);
        assertEquals(plan.messageId(), b.messageId());
        assertSame(banner, b.banner());
        String wire = objectMapper.writeValueAsString(b);
        assertTrue(wire.startsWith("{\"type\":\"banner\""), wire);
        ArgumentCaptor<ChatMessage> saved = ArgumentCaptor.forClass(ChatMessage.class);
        verify(repository, atLeastOnce()).save(saved.capture());
        ChatMessage reply = saved.getAllValues().stream().filter(m -> plan.messageId().equals(m.getId()))
                .reduce((a, c) -> c).orElseThrow();
        com.fasterxml.jackson.databind.JsonNode p = objectMapper.readTree(reply.getPayload());
        assertEquals(5.0, p.get("banner").get("historyUnits").asDouble());
        assertEquals(4.8, p.get("banner").get("historyMin").asDouble());
        assertEquals(3, p.get("banner").get("episodes").get("count").asInt());
    }

    @Test
    void borrowedGiFoodsArePersistedOnThePlanCard() throws Exception {
        MealPlan borrowed = new MealPlan(new NutritionRange(36, 40, 44), new NutritionRange(2, 2, 2),
                new NutritionRange(5, 5, 5), new NutritionRange(4, 4, 4), 55.0, null, 4.0, null,
                new PauseChoice(15, List.of(), 10.37, 5.6, "x"), false, null, List.of("teff \u2190 millet"));
        when(planService.plan(eq(user), any(), eq(NOW))).thenReturn(borrowed);
        llmSays("4 U with a 15 min pause.");

        flow.mealPrep(user, userMessage, new IncomingMessage("40 g teff", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("teff", 40.0)), "en", events::add);

        AssistantEvent.Plan plan = (AssistantEvent.Plan) events.get(0);
        assertEquals(List.of("teff \u2190 millet"), plan.plan().giBorrowedFoods());
        ArgumentCaptor<ChatMessage> saved = ArgumentCaptor.forClass(ChatMessage.class);
        verify(repository, atLeastOnce()).save(saved.capture());
        ChatMessage reply = saved.getAllValues().stream().filter(m -> plan.messageId().equals(m.getId()))
                .reduce((a, c) -> c).orElseThrow();
        com.fasterxml.jackson.databind.JsonNode p = objectMapper.readTree(reply.getPayload());
        assertEquals("teff \u2190 millet", p.get("plan").get("giBorrowedFoods").get(0).asText());
    }

    @Test
    void planCardWithoutBorrowedGiCarriesAnEmptyList() throws Exception {
        llmSays("4 U with a 15 min pause.");
        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);

        AssistantEvent.Plan plan = (AssistantEvent.Plan) events.get(0);
        ArgumentCaptor<ChatMessage> saved = ArgumentCaptor.forClass(ChatMessage.class);
        verify(repository, atLeastOnce()).save(saved.capture());
        ChatMessage reply = saved.getAllValues().stream().filter(m -> plan.messageId().equals(m.getId()))
                .reduce((a, c) -> c).orElseThrow();
        com.fasterxml.jackson.databind.JsonNode p = objectMapper.readTree(reply.getPayload());
        assertTrue(p.get("plan").get("giBorrowedFoods").isArray());
        assertEquals(0, p.get("plan").get("giBorrowedFoods").size());
    }

    @Test
    void noBannerEventWithoutAHistoryDose() {
        llmSays("4 U with a 15 min pause.");
        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);
        assertTrue(events.stream().noneMatch(e -> e instanceof AssistantEvent.Banner));
        verifyNoInteractions(banners);
    }

    @Test
    void diaryBuildGetsTheCardWithoutDosePauseOrExplanation() {
        flow.mealPrep(user, userMessage, new IncomingMessage("40 g rye bread", null, NOW, ZONE, null, null, null, true),
                List.of(new IntentClassifier.FoodItem("rye bread", 40.0)), "en", events::add);

        assertEquals(List.of(AssistantEvent.Plan.class, AssistantEvent.Done.class),
                events.stream().map(Object::getClass).toList());
        MealPlan plan = ((AssistantEvent.Plan) events.get(0)).plan();
        assertNull(plan.doseUnits());
        assertNull(plan.pause());
        assertEquals("DIARY_ONLY", plan.refusalCode());
        assertEquals(40.0, plan.carbs().mid());
        verifyNoInteractions(llm, banners);
    }
}
