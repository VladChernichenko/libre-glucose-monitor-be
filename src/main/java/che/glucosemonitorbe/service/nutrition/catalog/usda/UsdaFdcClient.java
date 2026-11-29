package che.glucosemonitorbe.service.nutrition.catalog.usda;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import che.glucosemonitorbe.service.nutrition.catalog.FoodNameTokens;
import che.glucosemonitorbe.service.nutrition.catalog.NutrientValues;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Looks up generic (Foundation / SR Legacy) foods in USDA FoodData Central. Never logs the API key. */
@Component
@Slf4j
public class UsdaFdcClient {

    private static final int CARBS = 1005;
    private static final int FIBER = 1079;
    private static final int PROTEIN = 1003;
    private static final int FAT = 1004;
    private static final int KCAL = 1008;
    private static final int PAGE_SIZE = 25;
    /** Forms whose per-100 g carbs are far above the food as eaten (dry beans ~62 g vs ~24 g cooked). */
    private static final Set<String> DRY_FORM_WORDS = Set.of(
            "uncooked", "dry", "dried", "dehydrated", "flour", "powder", "puffed");
    /** Asking for any of these ("dried apricots") also accepts the others ("Apricots, dried, uncooked"). */
    private static final Set<String> DRIED_GROUP = Set.of("uncooked", "dry", "dried", "dehydrated");
    private static final String DRY_SEEDS_PHRASE = "mature seeds, raw";
    /** A cooking method, not a dry form ("Fish, cod, Atlantic, cooked, dry heat"). */
    private static final String DRY_HEAT_PHRASE = "dry heat";
    /** Substitutes, sweetened and special variants: never picked unless the query names the word. */
    private static final Set<String> REJECT_UNLESS_ASKED = Set.of(
            "meatless", "imitation", "substitute", "non", "syrup", "sweetened", "sugar", "stewed", "glutinous",
            // a different product than the plain food: coconut oil for "coconut", evaporated milk for "milk 2%",
            // condensed soup (undiluted carbs), juice blends, chocolate almond milk, spinach/vegetable pasta
            "oil", "buttermilk", "evaporated", "condensed", "blend", "chocolate", "spinach", "vegetable",
            "tofu", "giblet", "drink", "cocktail", "calorie", "diet");
    /** USDA group names that open many descriptions ("Fish, cod, …", "Nuts, pistachio nuts, …"). */
    private static final Set<String> CATEGORY_WORDS = Set.of(
            "fish", "nut", "seed", "cereal", "beverage", "snack", "candie", "spice", "crustacean", "mollusk", "oil");
    /** Descriptive filler that says nothing about which food it is; not counted as an extra word. */
    private static final Set<String> NEUTRAL_WORDS = Set.of(
            "salt", "added", "drained", "enriched", "unenriched", "regular", "fluid", "ready", "eat", "prepared",
            "heat", "vitamin", "milkfat", "commercially", "commercial", "solid", "liquid", "unsalted", "salted");
    /** An all-caps word of three or more letters marks a branded row ("UNCLE BENS", "CHOBANI"). */
    private static final Pattern BRAND = Pattern.compile("\\b[A-Z][A-Z'&]{2,}\\b");

    private final UsdaProperties props;
    private final ObjectMapper mapper;

    public UsdaFdcClient(UsdaProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public boolean enabled() {
        return props.getApiKey() != null && !props.getApiKey().isBlank();
    }

    public Optional<UsdaFood> searchGeneric(String query, Duration timeout) {
        if (!enabled() || query == null || query.isBlank()) return Optional.empty();
        List<String> tokens = FoodNameTokens.tokens(query, false);
        if (tokens.isEmpty()) return Optional.empty();
        try {
            // dataType's comma and %20 are sent literally as FDC documents them; only the free text is encoded.
            URI uri = URI.create(props.getBaseUrl() + "/foods/search?query="
                    + URLEncoder.encode(query, StandardCharsets.UTF_8)
                    + "&dataType=Foundation,SR%20Legacy&pageSize=" + PAGE_SIZE + "&api_key="
                    + URLEncoder.encode(props.getApiKey(), StandardCharsets.UTF_8));
            HttpClient http = HttpClient.newBuilder().connectTimeout(timeout).build();
            HttpResponse<String> resp = http.send(
                    HttpRequest.newBuilder(uri).timeout(timeout).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                log.warn("USDA FDC search '{}' failed: HTTP {}", FoodNameTokens.loggable(query), resp.statusCode());
                return Optional.empty();
            }
            return pick(mapper.readTree(resp.body()), tokens, query);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("USDA FDC search '{}' interrupted", FoodNameTokens.loggable(query));
            return Optional.empty();
        } catch (Exception e) {
            // class name only: exception messages may echo the request URI (and thus the key)
            log.warn("USDA FDC search '{}' failed: {}", FoodNameTokens.loggable(query), e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Among acceptable hits, the plainest one wins: fewest description words the query didn't ask for
     * (ties keep FDC's order). USDA often ranks special variants first ("Rice, white, glutinous" before
     * "Rice, white, long-grain"), so taking the first acceptable hit is not safe for carb counts.
     */
    private Optional<UsdaFood> pick(JsonNode root, List<String> tokens, String queryText) {
        Set<String> queryStems = stems(tokens);
        Set<String> askedStems = stems(FoodNameTokens.tokens(queryText, true));
        Set<String> queryWords = Set.copyOf(tokens);
        JsonNode best = null;
        int bestScore = Integer.MAX_VALUE;
        for (JsonNode f : root.path("foods")) {
            String type = f.path("dataType").asText("");
            if (!type.equals("Foundation") && !type.equals("SR Legacy")) continue;
            String desc = f.path("description").asText("");
            if (BRAND.matcher(desc).find()) continue;
            String lower = desc.toLowerCase(Locale.ROOT);
            Set<String> descStems = stems(FoodNameTokens.tokens(lower, false));
            if (!descStems.containsAll(queryStems)) continue;
            if (!headMatches(lower, askedStems)) continue;
            if (dryForm(lower, queryWords)) continue;
            if (rejectedVariant(descStems, queryStems)) continue;
            if (nutrient(f, CARBS) == null) continue;
            int score = extraWords(lower, queryStems);
            if (score < bestScore) {
                best = f;
                bestScore = score;
            }
        }
        if (best == null) return Optional.empty();
        NutrientValues nv = new NutrientValues(nutrient(best, CARBS), orZero(nutrient(best, FIBER)),
                orZero(nutrient(best, PROTEIN)), orZero(nutrient(best, FAT)), orZero(nutrient(best, KCAL)));
        return Optional.of(new UsdaFood(best.path("fdcId").asLong(), best.path("description").asText(""),
                best.path("foodCategory").asText(null), nv));
    }

    /**
     * The description's leading segment must name only what was asked for (prep words and USDA group
     * names ignored): rejects "Rice cakes, …" for "rice", accepts "Fish, cod, …" for "cod".
     */
    private static boolean headMatches(String lowerDescription, Set<String> askedStems) {
        String[] segments = lowerDescription.split(",");
        // a query naming a group ("sunflower oil", "pumpkin seeds") needs a row that opens with that group,
        // so "Seeds, sunflower seed kernels, oil roasted" is not sunflower oil
        Set<String> askedGroups = new HashSet<>(askedStems);
        askedGroups.retainAll(CATEGORY_WORDS);
        if (!askedGroups.isEmpty()) {
            Set<String> first = stems(FoodNameTokens.tokens(segments[0], true));
            if (askedGroups.stream().noneMatch(first::contains)) return false;
        }
        boolean afterCategory = false;
        for (String segment : segments) {
            Set<String> head = new HashSet<>(stems(FoodNameTokens.tokens(segment, true)));
            boolean onlyCategory = !head.isEmpty() && CATEGORY_WORDS.containsAll(head);
            head.removeAll(CATEGORY_WORDS);
            if (onlyCategory) {
                afterCategory = true;
                continue;
            }
            if (head.isEmpty()) return false;
            // after a group name the food segment may carry a qualifier ("Nuts, coconut meat, raw"); the
            // qualifier still counts against the hit in extraWords
            return afterCategory
                    ? head.stream().anyMatch(askedStems::contains)
                    : askedStems.containsAll(head);
        }
        return false;
    }

    private static boolean rejectedVariant(Set<String> descStems, Set<String> queryStems) {
        for (String w : REJECT_UNLESS_ASKED) {
            if (descStems.contains(w) && !queryStems.contains(w)) return true;
        }
        return false;
    }

    private static int extraWords(String lowerDescription, Set<String> queryStems) {
        int extra = 0;
        for (String s : stems(FoodNameTokens.tokens(lowerDescription, true))) {
            if (!queryStems.contains(s) && !CATEGORY_WORDS.contains(s) && !NEUTRAL_WORDS.contains(s)) extra++;
        }
        return extra;
    }

    /** A dry/uncooked form the query did not ask for ("dry farro" may pick "Farro, pearled, dry, raw"). */
    static boolean dryForm(String lowerDescription, Set<String> queryWords) {
        boolean askedDried = queryWords.stream().anyMatch(DRIED_GROUP::contains);
        String text = lowerDescription.replace(DRY_HEAT_PHRASE, " ");
        for (String w : FoodNameTokens.tokens(text, false)) {
            if (!DRY_FORM_WORDS.contains(w) || queryWords.contains(w)) continue;
            if (askedDried && DRIED_GROUP.contains(w)) continue;
            return true;
        }
        return text.contains(DRY_SEEDS_PHRASE) && !queryWords.contains("raw");
    }

    /** Singular-ish stems so "nectarine" meets "Nectarines" and "pistachio" meets "pistachio nuts". */
    static Set<String> stems(List<String> words) {
        Set<String> out = new HashSet<>();
        for (String w : words) out.add(stem(w));
        return out;
    }

    static String stem(String w) {
        int n = w.length();
        if (n > 4 && w.endsWith("ies")) return w.substring(0, n - 3) + "y";
        if (n > 4 && (w.endsWith("oes") || w.endsWith("ches") || w.endsWith("shes") || w.endsWith("xes")
                || w.endsWith("sses"))) return w.substring(0, n - 2);
        if (n > 3 && w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") && !w.endsWith("is")) {
            return w.substring(0, n - 1);
        }
        return w;
    }

    private static Double nutrient(JsonNode food, int id) {
        for (JsonNode n : food.path("foodNutrients")) {
            if (n.path("nutrientId").asInt(-1) == id && n.hasNonNull("value")) return n.get("value").asDouble();
        }
        return null;
    }

    private static double orZero(Double d) {
        return d == null ? 0 : d;
    }
}
