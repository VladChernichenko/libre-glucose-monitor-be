package che.glucosemonitorbe.service.nutrition;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns the model's transcription of a nutrition table into numbers, or refuses it. The model only
 * copies what is printed; which column counts and whether it can be true is decided here, for any
 * package.
 */
final class LabelReader {

    private static final double MAX_BASIS_G = 2000;
    private static final double KCAL_SLACK = 10;

    private record Column(double basis, double kcal, double carbs, double protein, double fat, double fiber) {}

    private LabelReader() {}

    /** The product's own values, or {@link StatedNutrition#UNREADABLE}. */
    static StatedNutrition read(JsonNode label) {
        JsonNode columns = label.path("columns");
        List<JsonNode> nodes = new ArrayList<>();
        if (columns.isArray()) columns.forEach(nodes::add);
        else nodes.add(label);

        List<Column> own = new ArrayList<>();
        for (JsonNode n : nodes) {
            if (n.path("prepared").asBoolean(false)) continue; // with milk, water, other additions
            Column c = column(n);
            if (c == null) continue;
            if (!possible(c)) return StatedNutrition.UNREADABLE;
            own.add(c);
        }
        if (own.isEmpty() || !agree(own)) return StatedNutrition.UNREADABLE;
        // a serving column also says how much one serving weighs
        Column c = own.stream().filter(x -> x.basis() != 100).findFirst().orElse(own.get(0));
        return new StatedNutrition(c.carbs(), c.protein(), c.fat(), c.fiber(), c.basis());
    }

    /** Null when the weight, the calories or a macro is missing. Fibre alone may be absent. */
    private static Column column(JsonNode n) {
        for (String field : new String[]{"basisGrams", "kcal", "carbs", "protein", "fat"}) {
            if (!n.path(field).isNumber()) return null;
        }
        return new Column(n.path("basisGrams").asDouble(), n.path("kcal").asDouble(), n.path("carbs").asDouble(),
                n.path("protein").asDouble(), n.path("fat").asDouble(), n.path("fiber").asDouble(0));
    }

    /** The macros fit into the weight and account for the calories (fibre counted or not). */
    private static boolean possible(Column c) {
        if (c.basis() <= 0 || c.basis() > MAX_BASIS_G || c.kcal() < 0
                || c.carbs() < 0 || c.protein() < 0 || c.fat() < 0 || c.fiber() < 0) return false;
        if (c.carbs() + c.protein() + c.fat() + c.fiber() > c.basis() * 1.02) return false;
        double low = 4 * c.protein() + 9 * c.fat() + 4 * Math.max(0, c.carbs() - c.fiber());
        double high = 4 * c.protein() + 9 * c.fat() + 4 * c.carbs() + 2 * c.fiber();
        return c.kcal() >= low * 0.8 - KCAL_SLACK && c.kcal() <= high * 1.2 + KCAL_SLACK;
    }

    /** Several columns of the product itself must describe the same food. */
    private static boolean agree(List<Column> columns) {
        Column first = columns.get(0);
        for (Column c : columns) {
            double a = 100 / first.basis();
            double b = 100 / c.basis();
            if (differ(first.carbs() * a, c.carbs() * b) || differ(first.protein() * a, c.protein() * b)
                    || differ(first.fat() * a, c.fat() * b)) return false;
        }
        return true;
    }

    private static boolean differ(double a, double b) {
        return Math.abs(a - b) > Math.max(3, 0.25 * Math.max(a, b));
    }
}
