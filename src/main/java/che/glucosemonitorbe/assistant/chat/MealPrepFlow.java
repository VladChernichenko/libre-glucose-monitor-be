package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.assistant.common.ContextTag;
import che.glucosemonitorbe.assistant.mealplan.HistoryBanner;
import che.glucosemonitorbe.assistant.mealplan.HistoryBannerService;
import che.glucosemonitorbe.assistant.mealplan.MealActionService;
import che.glucosemonitorbe.exception.DosingRefusalReason;
import che.glucosemonitorbe.assistant.mealplan.MealMacros;
import che.glucosemonitorbe.assistant.mealplan.MealNutritionResolver;
import che.glucosemonitorbe.assistant.mealplan.MealPlan;
import che.glucosemonitorbe.assistant.mealplan.MealPlanService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * The meal-prep route (spec §6.4) and the free-text event proposal (§6.1 path 3):
 * nutrition -> {@link MealPlanService} -> {@code plan} event -> {@code banner} event (history dose, when the
 * plan has one) -> {@code episodes} event (top similar meals)
 * -> explanation (facts payload, number-guarded, sent as one token); or a
 * {@code proposal} event whose note is saved only on Confirm. The plan's state lives on the
 * assistant message's payload and is advanced by {@link MealActionService}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MealPrepFlow {

    public static final String INTENT_MEAL_PREP = "meal_prep";
    public static final String INTENT_MEAL_PREP_FAILED = "meal_prep_failed";
    public static final String INTENT_EVENT = "event";
    static final int MAX_COMMENT_LENGTH = 500;

    private final ChatHistoryService history;
    private final MealNutritionResolver nutrition;
    private final MealPlanService planService;
    private final MealActionService mealActions;
    private final ObjectMapper objectMapper;
    private final FactsService factsService;
    private final EpisodeRetrieval episodeRetrieval;
    private final GuardedReplyService guardedReply;
    private final HistoryBannerService bannerService;

    public void mealPrep(UUID userId, ChatMessage userMessage, IncomingMessage msg,
                         List<IntentClassifier.FoodItem> items, String language, Consumer<AssistantEvent> sink) {
        long start = System.currentTimeMillis();
        boolean ru = "ru".equals(language);
        userMessage.setIntent(INTENT_MEAL_PREP);
        history.save(userMessage);

        Optional<NutritionSnapshot> n = nutrition.resolve(userId, msg.photoKey(), msg.photoBytes(), msg.photoContentType(),
                msg.text(), items, msg.secondPhoto());
        if (n.isEmpty()) {
            String text = ru
                    ? "Не удалось распознать блюдо. Напишите продукты с весом, например «хлеб 40 г»."
                    : "I couldn't recognise the meal. Send the foods with weights, e.g. \"bread 40 g\".";
            mealActions.deletePhotoOfMessage(userId, userMessage.getId().toString());
            ObjectNode payload = history.newPayload().put("userMessageId", userMessage.getId().toString());
            ChatMessage reply = history.appendAssistant(userMessage, text, INTENT_MEAL_PREP_FAILED, payload, null,
                    System.currentTimeMillis() - start);
            sink.accept(new AssistantEvent.Token(text));
            sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), INTENT_MEAL_PREP_FAILED));
            return;
        }
        if ("UNMATCHED".equals(n.get().getSource())) {
            String names = String.join(", ", n.get().getNormalizedFoods());
            String text = ru
                    ? "\u0412\u0438\u0436\u0443 " + names + ", \u043d\u043e \u044d\u0442\u043e\u0433\u043e \u043f\u0440\u043e\u0434\u0443\u043a\u0442\u0430 \u043d\u0435\u0442 \u0432 \u043a\u0430\u0442\u0430\u043b\u043e\u0433\u0435, \u043f\u043e\u044d\u0442\u043e\u043c\u0443 \u0443\u0433\u043b\u0435\u0432\u043e\u0434\u044b \u043d\u0435 \u043f\u043e\u0441\u0447\u0438\u0442\u0430\u0442\u044c."
                    : "I see " + names + ", but that food is not in the catalog, so I can't estimate the carbs.";
            mealActions.deletePhotoOfMessage(userId, userMessage.getId().toString());
            ObjectNode payload = history.newPayload().put("userMessageId", userMessage.getId().toString());
            ChatMessage reply = history.appendAssistant(userMessage, text, INTENT_MEAL_PREP_FAILED, payload, null,
                    System.currentTimeMillis() - start);
            sink.accept(new AssistantEvent.Token(text));
            sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), INTENT_MEAL_PREP_FAILED));
            return;
        }

        if (NutritionSnapshot.UNREADABLE_LABEL.equals(n.get().getSource())) {
            String text = ru
                    ? "Не смог надёжно прочитать таблицу на упаковке. Снимите её ближе или напишите цифры."
                    : "I couldn't read the nutrition table reliably. Photograph it closer, or type the numbers.";
            mealActions.deletePhotoOfMessage(userId, userMessage.getId().toString());
            ObjectNode payload = history.newPayload().put("userMessageId", userMessage.getId().toString());
            ChatMessage reply = history.appendAssistant(userMessage, text, INTENT_MEAL_PREP_FAILED, payload, null,
                    System.currentTimeMillis() - start);
            sink.accept(new AssistantEvent.Token(text));
            sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), INTENT_MEAL_PREP_FAILED));
            return;
        }

        MealPlan plan = planService.plan(userId, n.get(), msg.clientNow());
        String description = description(msg, items, n.get());
        ObjectNode payload = history.newPayload()
                .put("userMessageId", userMessage.getId().toString())
                .put("language", language)
                .put("state", MealActionService.PLANNED)
                .put("description", description)
                .put("plannedAt", MealActionService.iso(msg.clientNow(), msg.zone()))
                .put("doseValidUntil",
                        MealActionService.iso(msg.clientNow().plus(MealActionService.DOSE_VALIDITY), msg.zone()));
        MealMacros macros = new MealMacros(plan.carbs().mid(), plan.fat().mid(),
                plan.protein().mid(), plan.fiber().mid(), plan.gi(), n.get().getFoodMassBreakdown());
        payload.set("meal", objectMapper.valueToTree(macros));
        if (n.get().getLabelNote() != null) payload.put("labelNote", n.get().getLabelNote());
        ArrayNode itemsNode = payload.putArray("items");
        for (IntentClassifier.FoodItem i : items) {
            ObjectNode item = itemsNode.addObject().put("name", i.name());
            // The weight of the stated pieces is kept too, or an edited plan would lose the number of them.
            Double grams = i.grams() != null ? i.grams()
                    : i.pieces() != null ? Double.valueOf(Math.round(nutrition.estimatedGrams(i))) : null;
            if (grams != null) item.put("grams", grams);
        }
        payload.set("plan", objectMapper.valueToTree(plan));
        // Both curves for the history banner; persisted so the chat history renders it too.
        HistoryBanner banner = plan.history() == null ? null
                : bannerService.build(userId, plan, macros, msg.clientNow()).orElse(null);
        if (banner != null) payload.set("banner", objectMapper.valueToTree(banner));
        ChatMessage reply = history.appendAssistant(userMessage, "", MealActionService.INTENT_MEAL_PLAN, payload,
                null, System.currentTimeMillis() - start);
        // Only the newest plan can be acted on; older PLANNED cards turn SUPERSEDED (TOOK ones never).
        // An edit re-plans through the chat ("prepare me for: ..."); it keeps the photo of the plan it replaces.
        boolean edit = msg.text() != null && msg.text().strip().toLowerCase().startsWith("prepare me for:");
        mealActions.supersedeOlderPlans(userId, reply.getId(), msg.clientNow(), edit ? userMessage.getId() : null,
                msg.zone());
        sink.accept(new AssistantEvent.Plan(reply.getId(), plan, payload.get("plannedAt").asText(),
                payload.get("doseValidUntil").asText()));
        if (banner != null) sink.accept(new AssistantEvent.Banner(reply.getId(), banner));

        FactsPayload.State state = null;
        FactsPayload.ForecastAccuracy accuracy = null;
        List<FactsPayload.EpisodeFacts> episodes = List.of();
        try {
            state = factsService.state(userId, msg.clientNow(), msg.zone());
            accuracy = factsService.forecastAccuracy(userId);
            episodes = episodeRetrieval.forPlan(userId, description, macros, msg.clientNow(), state.glucose(),
                    state.iob() == null ? 0.0 : state.iob());
        } catch (RuntimeException e) {
            // Episodes and state are context for the explanation; their absence must not fail the card.
            log.warn("Meal-prep facts incomplete for userId={}: {}", userId, e.toString());
        }
        TrackingSink tracked = new TrackingSink(sink);
        StringBuilder seen = new StringBuilder();
        String modelId = null;
        try {
            if (!episodes.isEmpty()) tracked.accept(new AssistantEvent.Episodes(episodes));
            FactsPayload facts = FactsPayload.builder()
                    .language(language)
                    .now(FactsService.wall(msg.clientNow()))
                    .state(state)
                    .forecastAccuracy(accuracy)
                    .plan(FactsService.plan(plan, description))
                    .episodes(episodes)
                    .build()
                    .withoutForecastWhileLearning();
            // With no trusted forecast there is nothing for a model to explain, and it must not
            // fill the gap with a dose of its own: the fixed text goes out as it is.
            boolean unreliable = DosingRefusalReason.FORECAST_UNRELIABLE.name().equals(plan.refusalCode());
            GuardedReplyService.Result r = unreliable
                    ? new GuardedReplyService.Result(AssistantPrompts.planTemplate(facts), null, 0, 1.0)
                    : guardedReply.reply(userId, facts,
                    offending -> AssistantPrompts.plan(facts, offending),
                    () -> AssistantPrompts.planTemplate(facts), language, tracked::gone, true);
            modelId = r.modelId();
            tracked.accept(new AssistantEvent.Token(r.text()));
            seen.append(r.text());
        } catch (RuntimeException e) {
            // The card already went out; a missing explanation (or a closed stream) must not fail it.
            log.warn("Meal-prep explanation failed for userId={}: {}", userId, e.toString());
        }
        history.updateReplyText(reply.getId(), seen.toString(), modelId, System.currentTimeMillis() - start);
        sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), MealActionService.INTENT_MEAL_PLAN));
    }

    public void proposeEvent(ChatMessage userMessage, String text, List<ContextTag> tags, String language,
                             Consumer<AssistantEvent> sink) {
        long start = System.currentTimeMillis();
        String comment = text.strip();
        if (comment.length() > MAX_COMMENT_LENGTH) comment = comment.substring(0, MAX_COMMENT_LENGTH);
        userMessage.setIntent(INTENT_EVENT);
        history.save(userMessage);

        ObjectNode payload = history.newPayload()
                .put("userMessageId", userMessage.getId().toString())
                .put("language", language)
                .put("state", MealActionService.PROPOSED)
                .put("comment", comment);
        ArrayNode tagsNode = payload.putArray("tags");
        tags.forEach(t -> tagsNode.add(t.name()));
        String names = tags.stream().map(t -> t.name().toLowerCase(Locale.ROOT).replace('_', ' '))
                .collect(Collectors.joining(", "));
        String reply = "ru".equals(language)
                ? "Записать заметку (" + names + ")? Нажмите «Подтвердить»."
                : "Save a note (" + names + ")? Tap Confirm to log it.";
        ChatMessage saved = history.appendAssistant(userMessage, reply, MealActionService.INTENT_EVENT_PROPOSAL,
                payload, null, System.currentTimeMillis() - start);
        sink.accept(new AssistantEvent.Proposal(saved.getId(), tags, comment));
        sink.accept(new AssistantEvent.Done(userMessage.getId(), saved.getId(), MealActionService.INTENT_EVENT_PROPOSAL));
    }

    private static String description(IncomingMessage msg, List<IntentClassifier.FoodItem> items, NutritionSnapshot n) {
        if (items != null && !items.isEmpty()) {
            return items.stream()
                    .map(i -> i.grams() == null ? i.name() : i.name() + " " + fmt(i.grams()) + " g")
                    .collect(Collectors.joining(", "));
        }
        if (n.getNormalizedFoods() != null && !n.getNormalizedFoods().isEmpty()) {
            return String.join(", ", n.getNormalizedFoods());
        }
        return msg.hasPhoto() ? "meal photo" : "meal";
    }

    private static String fmt(Double v) {
        if (v == null || !Double.isFinite(v)) return "?";
        double r = Math.round(v * 10.0) / 10.0;
        return r == Math.rint(r) ? String.valueOf((long) r) : String.valueOf(r);
    }
}
