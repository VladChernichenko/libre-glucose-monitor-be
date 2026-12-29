package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.ai.QwenGatewayService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Reads a nutrition table twice with the stronger label model and believes it only when both reads
 * agree: a made-up set of numbers can add up to its calories, but hardly comes out the same twice.
 */
@Slf4j
final class LabelCheck {

    static final String PROMPT = """
            Transcribe the nutrition table printed on the package of "%s" in the photo.
            Return only JSON: {"netGrams":number,"columns":[{"basisGrams":number,"prepared":boolean,
            "kcal":number,"carbs":number,"protein":number,"fat":number,"fiber":number}]}
            Give one entry in columns for EVERY column or line of values the table has; never choose,
            merge, convert or calculate. basisGrams is the weight printed for those values (100 for
            "per 100 g", the serving weight for "per serving" or "per portion"); leave it out if no weight
            is printed. prepared is true for values of the product mixed or cooked with milk, water or
            anything else (often marked with asterisks). kcal is the printed energy in kcal. Copy the
            numbers exactly (a decimal comma is a point); leave out any you cannot read, never guess.
            """;

    private LabelCheck() {}

    /** The agreed values, null when both reads find no table, or {@link StatedNutrition#UNREADABLE}. */
    static StatedNutrition read(QwenGatewayService gateway, ObjectMapper mapper, List<String> images, String food) {
        String prompt = PROMPT.formatted(food.replace('"', '\''));
        CompletableFuture<StatedNutrition> first = CompletableFuture.supplyAsync(() -> once(gateway, mapper, images, prompt));
        StatedNutrition second = once(gateway, mapper, images, prompt);
        StatedNutrition a = first.join();
        if (a == null && second == null) return null; // nothing printed: an ordinary photo of food
        if (a == null || second == null || a == StatedNutrition.UNREADABLE || second == StatedNutrition.UNREADABLE
                || !same(a, second)) {
            log.warn("Label of '{}' not trusted: first={} second={}", food, a, second);
            return StatedNutrition.UNREADABLE;
        }
        return a;
    }

    private static StatedNutrition once(QwenGatewayService gateway, ObjectMapper mapper, List<String> images,
                                        String prompt) {
        try {
            String raw = gateway.analyzeLabelSync(images, prompt);
            JsonNode table = mapper.readTree(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1));
            JsonNode columns = table.path("columns");
            return columns.isArray() && columns.isEmpty() ? null : LabelReader.read(table);
        } catch (Exception e) {
            log.warn("Label read failed: {}", e.getMessage());
            return StatedNutrition.UNREADABLE;
        }
    }

    private static boolean same(StatedNutrition a, StatedNutrition b) {
        return same(a.carbs(), a, b.carbs(), b) && same(a.protein(), a, b.protein(), b)
                && same(a.fat(), a, b.fat(), b) && same(a.fiber(), a, b.fiber(), b);
    }

    /** Compared per 100 g, so a serving column and a 100 g column of one table still match. */
    private static boolean same(double x, StatedNutrition a, double y, StatedNutrition b) {
        double p = x * 100 / a.basisGrams();
        double q = y * 100 / b.basisGrams();
        return Math.abs(p - q) <= Math.max(2, 0.05 * Math.max(p, q));
    }
}
