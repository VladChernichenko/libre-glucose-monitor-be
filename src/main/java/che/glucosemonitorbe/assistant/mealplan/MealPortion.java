package che.glucosemonitorbe.assistant.mealplan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.OptionalDouble;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The same foods at another total weight, rewritten in place on a meal plan message's payload. */
final class MealPortion {

    private static final Pattern GRAMS = Pattern.compile("(\\d+(?:[.,]\\d+)?)(\\s*g\\b)", Pattern.CASE_INSENSITIVE);
    private static final String[] MACROS = {"carbs", "fat", "protein", "fiber"};

    private MealPortion() {}

    /** The plan's total weight: the items' grams, else the grams written in the description. */
    static OptionalDouble totalGrams(JsonNode payload) {
        double total = 0;
        for (JsonNode item : payload.path("items")) total += item.path("grams").asDouble(0.0);
        if (total <= 0) {
            Matcher m = GRAMS.matcher(payload.path("description").asText(""));
            while (m.find()) total += number(m.group(1));
        }
        return total > 0 ? OptionalDouble.of(total) : OptionalDouble.empty();
    }

    /** Multiplies every weight and macro of the planned meal by {@code factor}. The dose is left alone. */
    static void scale(ObjectNode payload, double factor) {
        for (JsonNode item : payload.path("items")) multiply(item, "grams", factor);
        JsonNode meal = payload.path("meal");
        for (String macro : MACROS) multiply(meal, macro, factor);
        for (JsonNode food : meal.path("foods")) {
            multiply(food, "massG", factor);
            for (String macro : MACROS) multiply(food, macro, factor);
        }
        for (String macro : MACROS) {
            JsonNode range = payload.path("plan").path(macro);
            for (String bound : new String[]{"low", "mid", "high"}) multiply(range, bound, factor);
        }
        if (payload.hasNonNull("description")) {
            Matcher m = GRAMS.matcher(payload.get("description").asText());
            payload.put("description", m.replaceAll(r -> shown(round(number(r.group(1)) * factor)) + r.group(2)));
        }
    }

    private static void multiply(JsonNode node, String field, double factor) {
        if (node instanceof ObjectNode o && o.path(field).isNumber()) {
            o.put(field, round(o.get(field).asDouble() * factor));
        }
    }

    private static double number(String s) {
        return Double.parseDouble(s.replace(',', '.'));
    }

    private static double round(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String shown(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}
