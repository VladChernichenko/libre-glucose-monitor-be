package che.glucosemonitorbe.service.nutrition;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Numbers read from a label or typed by the person, any of them may be absent. {@code basisGrams} is
 * the weight they refer to (100 for "per 100 g", the column weight of a label); null means the whole
 * portion eaten.
 */
public record StatedNutrition(Double carbs, Double protein, Double fat, Double fiber, Double basisGrams) {

    private static final double MAX_PORTION_G = 2000;

    /** A label was there but could not be read for sure (compare by identity); it states nothing. */
    static final StatedNutrition UNREADABLE = new StatedNutrition(null, null, null, null, null);

    /** Reads {@code carbs/protein/fat/fiber} from untrusted model JSON; null when none is usable. */
    public static StatedNutrition of(JsonNode node, Double basisGrams) {
        double max = basisGrams != null ? basisGrams : MAX_PORTION_G;
        StatedNutrition s = new StatedNutrition(grams(node.path("carbs"), max), grams(node.path("protein"), max),
                grams(node.path("fat"), max), grams(node.path("fiber"), max), basisGrams);
        return s.isEmpty() ? null : s;
    }

    private static Double grams(JsonNode n, double max) {
        if (!n.isNumber()) return null;
        double v = n.asDouble();
        return Double.isFinite(v) && v >= 0 && v <= max ? v : null;
    }

    public boolean isEmpty() {
        return carbs == null && protein == null && fat == null && fiber == null;
    }

    int count() {
        int n = 0;
        for (Double v : new Double[]{carbs, protein, fat, fiber}) if (v != null) n++;
        return n;
    }
}
