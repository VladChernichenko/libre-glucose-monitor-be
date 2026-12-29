package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.ai.LlmGatewayService;
import che.glucosemonitorbe.assistant.common.ContextTag;
import che.glucosemonitorbe.service.nutrition.StatedNutrition;
import che.glucosemonitorbe.sick.SickSeverity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * One LLM call that classifies a chat message (meal prep / free-text event / question) and extracts
 * food items with optional weights and event context tags. The model's JSON is untrusted: the intent
 * must be a known value, names are trimmed and capped, grams must be positive and at most
 * {@link #MAX_GRAMS}, and only known {@link ContextTag}s survive. Any failure means QUESTION.
 * For questions it also extracts retrieval {@link Filters} (spec §6.7), validated the same way: dates
 * must parse and span at most {@link #MAX_RANGE_DAYS} days, food words are capped in count and length,
 * and the event kind must be a known {@link EventKind}; anything invalid is dropped.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IntentClassifier {

    public enum Intent { MEAL_PREP, EVENT, REMOVE, QUESTION, SICK_MODE }

    /**
     * @param grams       the weight the user stated, or null
     * @param pieces      the number of pieces or slices the user stated, or null
     * @param piecesGrams the model's typical weight of that many pieces, or null
     * @param diameterCm  the diameter the user stated (a pizza), or null
     * @param stated      the nutrition numbers the user stated for the food, or null
     */
    public record FoodItem(String name, Double grams, Double pieces, Double piecesGrams, Double diameterCm,
                           StatedNutrition stated) {
        public FoodItem(String name, Double grams, Double pieces, Double piecesGrams, Double diameterCm) {
            this(name, grams, pieces, piecesGrams, diameterCm, null);
        }

        public FoodItem(String name, Double grams, Double pieces, Double piecesGrams) {
            this(name, grams, pieces, piecesGrams, null);
        }

        public FoodItem(String name, Double grams) {
            this(name, grams, null, null, null);
        }
    }

    /** The kind of past episode a question asks about. */
    public enum EventKind { MEAL, CORRECTION, ACTIVITY, LOW }

    /** Optional question filters; null / empty fields mean "no filter". Dates are the user's calendar. */
    public record Filters(LocalDate fromDate, LocalDate toDate, List<String> foodWords, EventKind eventKind) {
        public static final Filters NONE = new Filters(null, null, List.of(), null);
    }

    /** What a REMOVE message names: the logged insulin units and/or carb grams; null = not stated. */
    public record RemoveTarget(Double insulin, Double carbs) {
        public static final RemoveTarget NONE = new RemoveTarget(null, null);
    }

    /** What a SICK_MODE message asks for; {@code severity} is null when the message states none. */
    public record SickCommand(Action action, SickSeverity severity) {
        public enum Action { START, END }
    }

    public record Classification(Intent intent, List<FoodItem> items, List<ContextTag> tags, Filters filters,
                                 RemoveTarget remove, SickCommand sick) {
        public Classification(Intent intent, List<FoodItem> items, List<ContextTag> tags, Filters filters,
                              RemoveTarget remove) {
            this(intent, items, tags, filters, remove, null);
        }

        public Classification(Intent intent, List<FoodItem> items, List<ContextTag> tags, Filters filters) {
            this(intent, items, tags, filters, RemoveTarget.NONE);
        }

        public Classification(Intent intent, List<FoodItem> items, List<ContextTag> tags) {
            this(intent, items, tags, Filters.NONE);
        }

        static Classification question() {
            return new Classification(Intent.QUESTION, List.of(), List.of());
        }
    }

    static final int MAX_NAME_LENGTH = 80;
    static final int MAX_ITEMS = 12;
    static final double MAX_GRAMS = 2000.0;
    static final double MAX_PIECES = 50.0;
    static final double MAX_DIAMETER_CM = 100.0;
    static final int MAX_FOOD_WORDS = 10;
    static final int MAX_FOOD_WORD_LENGTH = 40;
    static final int MAX_RANGE_DAYS = 90;
    static final double MAX_REMOVE_UNITS = 100.0;
    private static final String TAG_NAMES = Arrays.stream(ContextTag.values())
            .map(Enum::name).collect(Collectors.joining(", "));

    private final LlmGatewayService llm;
    private final ObjectMapper objectMapper;

    public Classification classify(String text) {
        return classify(text, null);
    }

    /** @param today the user's calendar date (for relative dates and the range check); null = unknown */
    public Classification classify(String text, LocalDate today) {
        String raw;
        try {
            raw = llm.completeJson(prompt(text, today));
        } catch (RuntimeException e) {
            log.warn("Intent classification unavailable, treating as a question: {}", e.getMessage());
            return Classification.question();
        }
        return parse(raw, today);
    }

    static String prompt(String text) {
        return prompt(text, null);
    }

    static String prompt(String text, LocalDate today) {
        return "Classify a message a person with type 1 diabetes sent to their assistant. "
                + "Return ONLY a JSON object: {\"intent\": \"MEAL_PREP\" | \"EVENT\" | \"REMOVE\" | \"SICK_MODE\" | \"QUESTION\", "
                + "\"items\": [{\"name\": string, \"grams\": number (only if the user stated a weight), "
                + "\"pieces\": number (only if the user stated a number of pieces or slices), "
                + "\"diameterCm\": number (only if the user stated a diameter), "
                + "\"piecesGrams\": number (your typical weight in grams of that many pieces; "
                + "a stated size such as a pizza diameter decides how heavy one piece is), "
                + "\"carbs\": number, \"protein\": number, \"fat\": number, \"fiber\": number "
                + "(only the grams of each the user stated for that food; a decimal comma is a point), "
                + "\"per100g\": true (only if they said those numbers are per 100 g)}], "
                + "\"tags\": [string], "
                + "\"filters\": {\"fromDate\": \"YYYY-MM-DD\", \"toDate\": \"YYYY-MM-DD\", \"foodWords\": [string], "
                + "\"eventKind\": \"MEAL\" | \"CORRECTION\" | \"ACTIVITY\" | \"LOW\"}, "
                + "\"remove\": {\"insulin\": number, \"carbs\": number}, "
                + "\"sick\": {\"action\": \"START\" | \"END\", \"severity\": \"MILD\" | \"MODERATE\" | \"SEVERE\" | null}}. "
                + "MEAL_PREP: the user is about to eat or asks to prepare for a meal, or names a food with its "
                + "nutrition numbers; list each food item. "
                + "EVENT: the user reports something that happened (not food); tags may only be from: "
                + TAG_NAMES + ". "
                + "REMOVE: the user asks to remove, delete or undo something they logged (a dose, carbs, a "
                + "note); remove holds the insulin units and/or carb grams they name, omitted when not stated. "
                + "SICK_MODE: a present-tense statement about the user's own current state: being ill "
                + "(\"I'm sick\", \"I have a fever\", \"я заболел\", \"у меня температура\") is action START; "
                + "recovering (\"I'm better\", \"I've recovered\", \"выздоровел\") is action END. A remark about a "
                + "past moment (\"felt sick after lunch\") is EVENT with tag ILLNESS, not SICK_MODE. Give "
                + "severity only when the message states it (a temperature of 37.5-38.5 C is MODERATE, above "
                + "38.5 C is SEVERE, \"mild cold\" or \"runny nose\" is MILD), otherwise null. "
                + "QUESTION: anything else. Items are empty unless MEAL_PREP; tags are empty unless EVENT. "
                + "filters only for a QUESTION about past events and only what the question states: a date "
                + "range it mentions, food words it names, and the kind of past event it asks about; omit "
                + "unknown fields, and omit filters entirely when the message is not about the past. "
                + (today == null ? "" : "Today is " + today + ". ")
                + "No markdown, no extra text.\nMessage:\n" + text;
    }

    Classification parse(String raw) {
        return parse(raw, null);
    }

    Classification parse(String raw, LocalDate today) {
        JsonNode root;
        try {
            root = objectMapper.readTree(stripFence(raw));
        } catch (Exception e) {
            log.warn("Intent classifier returned non-JSON; treating as a question");
            return Classification.question();
        }
        if (root == null || !root.isObject()) return Classification.question();
        Intent intent;
        try {
            intent = Intent.valueOf(root.path("intent").asText("").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Classification.question();
        }
        SickCommand sick = null;
        if (intent == Intent.SICK_MODE) {
            sick = sickCommand(root.path("sick"));
            if (sick == null) return Classification.question();
        }
        Filters filters = intent == Intent.QUESTION ? filters(root.path("filters"), today) : Filters.NONE;
        RemoveTarget remove = intent == Intent.REMOVE ? removeTarget(root.path("remove")) : RemoveTarget.NONE;
        return new Classification(intent, items(root.path("items")), tags(root.path("tags")), filters, remove, sick);
    }

    /** Null when the action is missing or unknown; an unknown or unselectable severity becomes null. */
    static SickCommand sickCommand(JsonNode node) {
        if (!node.isObject() || !node.path("action").isTextual()) return null;
        SickCommand.Action action;
        try {
            action = SickCommand.Action.valueOf(node.path("action").asText().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
        SickSeverity severity = null;
        if (node.path("severity").isTextual()) {
            try {
                SickSeverity s = SickSeverity.valueOf(node.path("severity").asText().strip().toUpperCase(Locale.ROOT));
                severity = s.selectable() ? s : null;
            } catch (IllegalArgumentException ignored) {
                // unknown severity: dropped
            }
        }
        return new SickCommand(action, severity);
    }

    static RemoveTarget removeTarget(JsonNode node) {
        if (!node.isObject()) return RemoveTarget.NONE;
        return new RemoveTarget(positive(node.path("insulin"), MAX_REMOVE_UNITS), positive(node.path("carbs"), MAX_GRAMS));
    }

    private static Double positive(JsonNode n, double max) {
        if (!n.isNumber()) return null;
        double v = n.asDouble();
        return Double.isFinite(v) && v > 0 && v <= max ? v : null;
    }

    static Filters filters(JsonNode node, LocalDate today) {
        if (!node.isObject()) return Filters.NONE;
        LocalDate from = date(node.path("fromDate"));
        LocalDate to = date(node.path("toDate"));
        LocalDate end = to != null ? to : today;
        boolean badRange = from != null && end != null
                && (end.isBefore(from) || ChronoUnit.DAYS.between(from, end) > MAX_RANGE_DAYS);
        boolean future = today != null && ((from != null && from.isAfter(today)) || (to != null && to.isAfter(today.plusDays(1))));
        if (badRange || future) {
            from = null;
            to = null;
        }
        return new Filters(from, to, foodWords(node.path("foodWords")), eventKind(node.path("eventKind")));
    }

    private static LocalDate date(JsonNode node) {
        if (!node.isTextual()) return null;
        try {
            return LocalDate.parse(node.asText().strip());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static List<String> foodWords(JsonNode node) {
        if (!node.isArray()) return List.of();
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode w : node) {
            if (out.size() >= MAX_FOOD_WORDS) break;
            if (!w.isTextual()) continue;
            String word = w.asText().replaceAll("\\p{Cntrl}", " ").strip().toLowerCase(Locale.ROOT);
            if (word.isBlank()) continue;
            if (word.length() > MAX_FOOD_WORD_LENGTH) word = word.substring(0, MAX_FOOD_WORD_LENGTH);
            out.add(word);
        }
        return List.copyOf(out);
    }

    private static EventKind eventKind(JsonNode node) {
        if (!node.isTextual()) return null;
        try {
            return EventKind.valueOf(node.asText().strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<FoodItem> items(JsonNode node) {
        List<FoodItem> out = new ArrayList<>();
        if (!node.isArray()) return out;
        for (JsonNode item : node) {
            if (out.size() >= MAX_ITEMS) break;
            if (!item.isObject() || !item.path("name").isTextual()) continue;
            String name = item.path("name").asText().strip().replaceAll("\\p{Cntrl}", " ");
            if (name.isBlank()) continue;
            if (name.length() > MAX_NAME_LENGTH) name = name.substring(0, MAX_NAME_LENGTH);
            Double pieces = positive(item.path("pieces"), MAX_PIECES);
            out.add(new FoodItem(name, positive(item.path("grams"), MAX_GRAMS), pieces,
                    pieces == null ? null : positive(item.path("piecesGrams"), MAX_GRAMS),
                    positive(item.path("diameterCm"), MAX_DIAMETER_CM),
                    StatedNutrition.of(item, item.path("per100g").asBoolean(false) ? 100.0 : null)));
        }
        return out;
    }

    private static List<ContextTag> tags(JsonNode node) {
        Set<ContextTag> out = new LinkedHashSet<>();
        if (!node.isArray()) return List.of();
        for (JsonNode t : node) {
            if (!t.isTextual()) continue;
            try {
                out.add(ContextTag.valueOf(t.asText().trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // unknown tag: dropped
            }
        }
        return List.copyOf(out);
    }

    private static String stripFence(String raw) {
        if (raw == null) return "";
        String s = raw.strip();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            int lastFence = s.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) s = s.substring(firstNewline + 1, lastFence);
        }
        return s.strip();
    }
}
