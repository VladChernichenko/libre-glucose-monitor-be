package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.assistant.common.CgmFreshnessService;
import che.glucosemonitorbe.assistant.common.CgmReadingDTO;
import che.glucosemonitorbe.assistant.quicklog.AssistantNoteWriter;
import che.glucosemonitorbe.assistant.quicklog.QuickLogCommand;
import che.glucosemonitorbe.assistant.quicklog.QuickLogParser;
import che.glucosemonitorbe.assistant.quicklog.QuickLogRejectedException;
import che.glucosemonitorbe.dto.AiAnalysisRequest;
import che.glucosemonitorbe.dto.ClientTimeInfo;
import che.glucosemonitorbe.dto.GlucoseCalculationsRequest;
import che.glucosemonitorbe.dto.GlucoseCalculationsResponse;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.exception.ResourceNotFoundException;
import che.glucosemonitorbe.service.GlucoseCalculationsService;
import che.glucosemonitorbe.service.InsulinCalculatorService;
import che.glucosemonitorbe.service.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Routes one chat message: quick-log shorthand (no LLM) first; then a photo, or text the
 * {@link IntentClassifier} calls MEAL_PREP, goes to {@link MealPrepFlow}; a recognised free-text event
 * is proposed as a tagged note; everything else takes the LLM question path. Persists the user message and the assistant reply and emits NDJSON events.
 *
 * <p>Question path (spec §6.7-6.8): a {@link FactsPayload} (state on the assistant clock, retrieved episodes,
 * clinical passages with citation ids, recent turns) goes to the LLM. Events in order: {@code episodes} (top
 * {@link #EPISODES_SHOWN}), {@code citations} (the passages' chips), then the reply, buffered behind the
 * number guard and sent as one {@code token} event, then {@code done}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantService {

    public static final String INTENT_QUICK_LOG = "quick_log";
    public static final String INTENT_QUICK_LOG_REJECTED = "quick_log_rejected";
    public static final String INTENT_QUESTION = "question";
    public static final String INTENT_QUESTION_FAILED = "question_failed";

    static final int RECENT_TURNS = 10;
    static final int EPISODES_SHOWN = 5;
    private static final int FORECAST_HOURS = 4;
    private static final Pattern CYRILLIC = Pattern.compile("\\p{IsCyrillic}");
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    /** Max time the Logged event may wait for forecastMin before it is sent with null. */
    static final Duration FORECAST_BUDGET = Duration.ofMillis(300);
    /**
     * Bounded pool for the forecast lookup. A lookup that overruns the budget keeps running here
     * (its result is discarded), so the pool and queue are small and saturation means "skip".
     */
    private static final ExecutorService FORECAST_EXECUTOR = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8), r -> {
                Thread t = new Thread(r, "assistant-forecast");
                t.setDaemon(true);
                return t;
            });

    private final QuickLogParser quickLogParser;
    private final AssistantNoteWriter noteWriter;
    private final ChatHistoryService history;
    private final GlucoseCalculationsService calculationsService;
    private final InsulinCalculatorService insulinCalculatorService;
    private final CgmFreshnessService cgmFreshnessService;
    private final UserService userService;
    private final ObjectMapper objectMapper;
    private final IntentClassifier intentClassifier;
    private final MealPrepFlow mealPrepFlow;
    private final FactsService factsService;
    private final EpisodeRetrieval episodeRetrieval;
    private final RecentPlanFacts recentPlanFacts;
    private final NoteRemovalFlow noteRemovalFlow;
    private final GuardedReplyService guardedReply;
    private final SickModeFlow sickModeFlow;
    private final DosePurposeService dosePurpose;
    /** Overridable in tests. */
    Duration forecastBudget = FORECAST_BUDGET;

    /** Result of an undo: {@code undone} is false when there was nothing (left) to undo. */
    public record UndoResult(UUID messageId, List<UUID> noteIds, boolean undone) {}

    public void handle(UUID userId, IncomingMessage msg, Consumer<AssistantEvent> sink) {
        if (!msg.hasText() && !msg.hasPhoto()) {
            throw new IllegalArgumentException("Message needs text or a photo");
        }
        String language = detectLanguage(msg.text());
        ChatMessage userMessage = history.appendUser(userId, msg.text(), msg.photoKey(), Instant.now());

        // A photo always means meal prep (Task 15), never a quick-log.
        if (msg.hasText() && !msg.hasPhoto()) {
            Optional<QuickLogCommand> cmd = quickLogParser.parse(msg.text(), msg.clientNow());
            if (cmd.isPresent()) {
                quickLog(userId, userMessage, cmd.get(), msg, language, sink);
                return;
            }
        }
        if (msg.hasPhoto()) {
            mealPrepFlow.mealPrep(userId, userMessage, msg, List.of(), language, sink);
            return;
        }
        IntentClassifier.Classification c = intentClassifier.classify(msg.text(),
                msg.clientNow() == null ? null : msg.clientNow().toLocalDate());
        if (c.intent() == IntentClassifier.Intent.MEAL_PREP) {
            mealPrepFlow.mealPrep(userId, userMessage, msg, c.items(), language, sink);
            return;
        }
        if (c.intent() == IntentClassifier.Intent.REMOVE) {
            noteRemovalFlow.propose(userId, userMessage, c.remove(), msg.clientNow(), language, sink);
            return;
        }
        if (msg.diary() && c.intent() == IntentClassifier.Intent.SICK_MODE) {
            diaryOnlyReply(userMessage, language, sink);
            return;
        }
        if (c.intent() == IntentClassifier.Intent.SICK_MODE && c.sick() != null) {
            sickModeFlow.propose(userId, userMessage, c.sick(), language, sink);
            return;
        }
        if (c.intent() == IntentClassifier.Intent.EVENT && !c.tags().isEmpty()) {
            mealPrepFlow.proposeEvent(userMessage, msg.text(), c.tags(), language, sink);
            return;
        }
        if (msg.diary()) {
            diaryOnlyReply(userMessage, language, sink);
            return;
        }
        question(userId, userMessage, msg, c.filters(), language, sink);
    }

    /** The diary build answers no questions: an answer could read as dosing or treatment advice. */
    private void diaryOnlyReply(ChatMessage userMessage, String language, Consumer<AssistantEvent> sink) {
        String text = "ru".equals(language)
                ? "Здесь я веду только дневник: записываю еду, инсулин, глюкозу и активность. "
                        + "По вопросам о лечении и дозах обратитесь к врачу."
                : "I only keep your diary here: food, insulin, glucose and activity. "
                        + "For questions about treatment or doses, ask your care team.";
        ChatMessage reply = history.appendAssistant(userMessage, text, INTENT_QUESTION,
                history.newPayload().put("userMessageId", userMessage.getId().toString()), null, 0L);
        sink.accept(new AssistantEvent.Token(text));
        sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), INTENT_QUESTION));
    }

    private void quickLog(UUID userId, ChatMessage userMessage, QuickLogCommand cmd, IncomingMessage msg,
                          String language, Consumer<AssistantEvent> sink) {
        String text = msg.text();
        LocalDateTime clientNow = msg.clientNow();
        long start = System.currentTimeMillis();
        AssistantNoteWriter.WriteResult result;
        try {
            result = noteWriter.write(userId, cmd, userMessage.getId());
        } catch (QuickLogRejectedException e) {
            ObjectNode payload = history.newPayload().put("userMessageId", userMessage.getId().toString());
            ChatMessage reply = history.appendAssistant(userMessage, e.getMessage(), INTENT_QUICK_LOG_REJECTED,
                    payload, null, System.currentTimeMillis() - start);
            sink.accept(new AssistantEvent.Token(e.getMessage()));
            sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), INTENT_QUICK_LOG_REJECTED));
            return;
        }

        userMessage.setIntent(INTENT_QUICK_LOG);
        userMessage.setNoteIds(history.writeNoteIds(result.noteIds()));
        if (result.hypoEventId() != null) {
            userMessage.setPayload(history.newPayload().put("hypoEventId", result.hypoEventId().toString()).toString());
        }
        history.save(userMessage);

        // The diary build reports what was logged and nothing computed from it.
        double iob = msg.diary() ? 0 : currentIob(userId, clientNow);
        Forecast forecast = msg.diary() ? null : forecast(userId, clientNow);
        Double forecastMin = forecast == null ? null : forecast.lowest();
        String summary = summary(cmd, clientNow, msg.diary() ? null : iob, forecastMin, language);
        AssistantEvent.Logged logged = new AssistantEvent.Logged(result.noteIds(), summary, iob, forecastMin,
                msg.diary() ? null
                        : dosePurpose.followUp(userId, text, cmd, clientNow, result.noteIds(), forecastMin));

        ObjectNode payload = objectMapper.valueToTree(logged);
        payload.put("userMessageId", userMessage.getId().toString());
        ChatMessage reply = history.appendAssistant(userMessage, summary, INTENT_QUICK_LOG, payload, null,
                System.currentTimeMillis() - start);
        sink.accept(logged);
        sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), INTENT_QUICK_LOG));
    }

    private void question(UUID userId, ChatMessage userMessage, IncomingMessage msg, IntentClassifier.Filters filters,
                          String language, Consumer<AssistantEvent> sink) {
        long start = System.currentTimeMillis();
        StringBuilder seen = new StringBuilder();
        ObjectNode payload = history.newPayload().put("language", language);
        GuardedReplyService.Result result;
        TrackingSink tracked = new TrackingSink(sink);
        try {
            String question = msg.hasText() ? msg.text().trim() : "(The user sent a photo without text.)";
            List<FactsPayload.TurnFacts> turns = new ArrayList<>(FactsService.turns(
                    history.recentTurns(userId, userMessage.getCreatedAt(), RECENT_TURNS)));
            turns.add(new FactsPayload.TurnFacts("user", question)); // its numbers are the user's own facts
            FactsPayload.State state = withForecast(
                    factsService.state(userId, msg.clientNow(), msg.zone()), forecast(userId, msg.clientNow()));
            List<FactsPayload.EpisodeFacts> episodes = optional("episodes", userId, () ->
                    episodeRetrieval.forQuestion(userId, question, filters, state, msg.clientNow(), msg.zone()));
            RecentPlanFacts.Context recentPlan = recentPlan(userId, userMessage.getCreatedAt());
            FactsPayload facts = FactsPayload.builder()
                    .language(language)
                    .now(FactsService.wall(msg.clientNow()))
                    .state(state)
                    .forecastAccuracy(forecastAccuracy(userId))
                    .plan(recentPlan == null ? null : recentPlan.plan())
                    .history(recentPlan == null ? null : recentPlan.history())
                    .episodes(episodes)
                    .citations(optional("citations", userId, () -> factsService.citations(question, state)))
                    .turns(turns)
                    .build()
                    .withoutForecastWhileLearning();
            List<FactsPayload.EpisodeFacts> shown = shown(episodes);
            if (!shown.isEmpty()) {
                payload.set("episodes", objectMapper.valueToTree(shown));
                tracked.accept(new AssistantEvent.Episodes(shown));
            }
            result = guardedReply.reply(userId, facts, offending -> AssistantPrompts.question(facts, question, offending),
                    () -> AssistantPrompts.questionTemplate(facts), language, tracked::gone);
            tracked.accept(new AssistantEvent.Token(result.text()));
            seen.append(result.text()); // only what actually reached the client
        } catch (RuntimeException e) {
            log.warn("Assistant question path failed for userId={}", userId, e);
            String text = seen.length() > 0 ? seen.toString()
                    : ("ru".equals(language) ? "Не удалось получить ответ." : "The reply could not be generated.");
            ChatMessage reply = history.appendAssistant(userMessage, text, INTENT_QUESTION_FAILED, payload, null,
                    System.currentTimeMillis() - start);
            try {
                sink.accept(new AssistantEvent.Error("Assistant reply failed"));
            } catch (RuntimeException closed) {
                log.debug("Assistant stream already closed for userId={} reply={}", userId, reply.getId());
            }
            return;
        }
        ChatMessage reply = history.appendAssistant(userMessage, seen.toString(), INTENT_QUESTION, payload,
                result.modelId(), System.currentTimeMillis() - start);
        sink.accept(new AssistantEvent.Done(userMessage.getId(), reply.getId(), INTENT_QUESTION));
    }

    private static FactsPayload.State withForecast(FactsPayload.State s, Forecast f) {
        if (f == null) return s;
        return s.toBuilder().forecastIn2h(f.in2h()).forecastLowest4h(f.lowest()).forecastHighest4h(f.highest()).build();
    }

    /** The recent meal plan the question may refer to; optional like the other retrieval context. */
    private RecentPlanFacts.Context recentPlan(UUID userId, java.time.Instant before) {
        try {
            return recentPlanFacts.load(userId, before).orElse(null);
        } catch (RuntimeException e) {
            log.warn("Assistant recent plan unavailable for userId={}: {}", userId, e.toString());
            return null;
        }
    }

    /** Retrieval context is optional: a failure means "none", never a failed reply. */
    /** The twin's forecast hit rate; context only, so a failure means none. */
    private FactsPayload.ForecastAccuracy forecastAccuracy(UUID userId) {
        try {
            return factsService.forecastAccuracy(userId);
        } catch (RuntimeException e) {
            log.warn("Assistant forecastAccuracy unavailable for userId={}: {}", userId, e.toString());
            return null;
        }
    }

    private static <T> List<T> optional(String what, UUID userId, java.util.function.Supplier<List<T>> s) {
        try {
            List<T> v = s.get();
            return v == null ? List.of() : v;
        } catch (RuntimeException e) {
            log.warn("Assistant {} unavailable for userId={}: {}", what, userId, e.toString());
            return List.of();
        }
    }

    /**
     * The episodes shown as cards: at most {@link #EPISODES_SHOWN}, taken round-robin across kinds so a
     * question about everything does not show only meals. Order within a kind is the retrieval order.
     */
    static List<FactsPayload.EpisodeFacts> shown(List<FactsPayload.EpisodeFacts> episodes) {
        if (episodes == null || episodes.isEmpty()) return List.of();
        Map<String, Deque<FactsPayload.EpisodeFacts>> byKind = new LinkedHashMap<>();
        episodes.forEach(e -> byKind.computeIfAbsent(e.kind(), k -> new ArrayDeque<>()).add(e));
        List<FactsPayload.EpisodeFacts> out = new ArrayList<>();
        while (out.size() < EPISODES_SHOWN && byKind.values().stream().anyMatch(d -> !d.isEmpty())) {
            for (Deque<FactsPayload.EpisodeFacts> d : byKind.values()) {
                if (!d.isEmpty() && out.size() < EPISODES_SHOWN) out.add(d.poll());
            }
        }
        return out;
    }

    /**
     * Undoes the notes a quick-log message created. {@code messageId} may be the user message or the
     * assistant reply to it. Only the owner may undo (others get 404); a repeat undo is a no-op.
     */
    public UndoResult undo(UUID userId, UUID messageId) {
        ChatMessage message = ownedMessage(userId, messageId);
        if (message.getRole() == ChatMessage.Role.ASSISTANT) {
            String userMessageId = history.readPayload(message).path("userMessageId").asText(null);
            if (userMessageId == null) {
                return new UndoResult(messageId, List.of(), false);
            }
            message = ownedMessage(userId, UUID.fromString(userMessageId));
        }
        List<UUID> noteIds = history.readNoteIds(message);
        ObjectNode payload = history.readPayload(message);
        if (noteIds.isEmpty() || payload.path("undone").asBoolean(false)) {
            return new UndoResult(message.getId(), noteIds, false);
        }
        String hypo = payload.path("hypoEventId").asText(null);
        noteWriter.undo(userId, new AssistantNoteWriter.WriteResult(noteIds, hypo == null ? null : UUID.fromString(hypo)));
        payload.put("undone", true);
        message.setPayload(payload.toString());
        history.save(message);
        return new UndoResult(message.getId(), noteIds, true);
    }

    private ChatMessage ownedMessage(UUID userId, UUID id) {
        return history.find(id)
                .filter(m -> userId.equals(m.getUserId()))
                .orElseThrow(() -> new ResourceNotFoundException("Chat message not found: " + id));
    }

    static String detectLanguage(String text) {
        return text != null && CYRILLIC.matcher(text).find() ? "ru" : "en";
    }

    private double currentIob(UUID userId, LocalDateTime clientNow) {
        GlucoseCalculationsService.ActiveCobIobInputs inputs = calculationsService.activeCobIobInputs(userId, clientNow);
        double iob = insulinCalculatorService.calculateTotalActiveInsulin(inputs.insulinEntries(), clientNow,
                inputs.rapidIob().diaHours(), inputs.rapidIob().peakMinutes());
        return Math.round(iob * 100.0) / 100.0;
    }

    /** The dashboard forecast over the next 4 h: the value near +2 h, the lowest and the highest point. */
    record Forecast(Double in2h, Double lowest, Double highest) {}

    /** The dashboard forecast summary; null without a fresh CGM reading or when it is unavailable. */
    private Forecast forecast(UUID userId, LocalDateTime clientNow) {
        Optional<CgmReadingDTO> reading = cgmFreshnessService.freshReading(userId, Instant.now());
        if (reading.isEmpty()) return null;
        try {
            return CompletableFuture
                    .supplyAsync(() -> computeForecast(userId, clientNow, reading.get()), FORECAST_EXECUTOR)
                    .completeOnTimeout(null, forecastBudget.toMillis(), TimeUnit.MILLISECONDS)
                    .exceptionally(e -> {
                        log.warn("Assistant forecast unavailable for userId={}: {}", userId, e.getMessage());
                        return null;
                    })
                    .join();
        } catch (RejectedExecutionException e) {
            log.warn("Assistant forecast skipped for userId={}: forecast pool saturated", userId);
            return null;
        }
    }

    private Forecast computeForecast(UUID userId, LocalDateTime clientNow, CgmReadingDTO reading) {
        GlucoseCalculationsResponse resp = calculationsService.calculateGlucoseData(
                GlucoseCalculationsRequest.builder()
                        // calculateGlucoseData resolves this field by username, not UUID.
                        .userId(userService.getUserById(userId).getUsername())
                        .currentGlucose(reading.mmol())
                        .predictionHorizonMinutes(FORECAST_HOURS * 60)
                        // timestamp only: no timezone, so this read never rewrites the user's zone
                        .clientTimeInfo(ClientTimeInfo.builder().timestamp(clientNow.toString()).build())
                        .build());
        List<PredictionPointDTO> path = resp.getPredictionPath();
        if (path == null) return null;
        LocalDateTime horizon = clientNow.plusHours(FORECAST_HOURS);
        List<PredictionPointDTO> within = path.stream()
                .filter(p -> p.getPredictedGlucose() != null)
                .filter(p -> p.getTimestamp() == null || !p.getTimestamp().isAfter(horizon))
                .toList();
        if (within.isEmpty()) return null;
        LocalDateTime twoHours = clientNow.plusHours(2);
        Double in2h = within.stream().filter(p -> p.getTimestamp() != null)
                .min(java.util.Comparator.comparingLong(p ->
                        Math.abs(java.time.Duration.between(twoHours, p.getTimestamp()).toMinutes())))
                .map(p -> round1(p.getPredictedGlucose())).orElse(null);
        java.util.DoubleSummaryStatistics stats = within.stream()
                .mapToDouble(PredictionPointDTO::getPredictedGlucose).summaryStatistics();
        return new Forecast(in2h, round1(stats.getMin()), round1(stats.getMax()));
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    static String summary(QuickLogCommand cmd, LocalDateTime clientNow, Double iob, Double forecastMin, String lang) {
        boolean ru = "ru".equals(lang);
        String u = ru ? " ЕД" : " U";
        String g = ru ? " г" : " g";
        String what = switch (cmd.kind()) {
            case RAPID -> fmt(cmd.units()) + u;
            case RAPID_WITH_MEAL -> fmt(cmd.units()) + u + " + " + fmt(cmd.carbs()) + g;
            case MEAL -> fmt(cmd.carbs()) + g;
            case FAST_SUGAR -> fmt(cmd.carbs()) + g + (ru ? " быстрых углеводов" : " fast carbs");
            case LONG_ACTING -> fmt(cmd.units()) + u + (ru ? " базального" : " long-acting");
            case GLUCOSE -> (ru ? "глюкометр " : "glucometer ") + fmt(cmd.glucose()) + (ru ? " ммоль/л" : " mmol/L");
        };
        StringBuilder sb = new StringBuilder(ru ? "Записано " : "Logged ").append(what);
        if (cmd.at() != null && cmd.at().isBefore(clientNow.minusMinutes(1))) {
            sb.append(ru ? " в " : " at ").append(cmd.at().format(HH_MM));
        }
        if (iob != null) sb.append(". IOB ").append(fmt(iob)).append(u);
        if (forecastMin != null) {
            sb.append(ru ? ", минимум " : ", lowest ").append(fmt(forecastMin))
                    .append(ru ? " в ближайшие 4 ч" : " in the next 4 h");
        }
        return sb.append('.').toString();
    }

    private static String fmt(Double v) {
        if (v == null) return "?";
        double r = Math.round(v * 10.0) / 10.0;
        return r == Math.rint(r) ? String.valueOf((long) r) : String.valueOf(r);
    }
}
