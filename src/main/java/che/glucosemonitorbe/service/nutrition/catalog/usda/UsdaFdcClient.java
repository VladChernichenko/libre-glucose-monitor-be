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
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Looks up generic (Foundation / SR Legacy) foods in USDA FoodData Central. Never logs the API key. */
@Component
@Slf4j
public class UsdaFdcClient {

    private static final int CARBS = 1005;
    private static final int FIBER = 1079;
    private static final int PROTEIN = 1003;
    private static final int FAT = 1004;
    private static final int KCAL = 1008;
    /** Forms whose per-100 g carbs are far above the food as eaten (dry beans ~62 g vs ~24 g cooked). */
    private static final Set<String> DRY_FORM_WORDS = Set.of(
            "uncooked", "dry", "dried", "dehydrated", "flour", "powder", "puffed");
    private static final String DRY_SEEDS_PHRASE = "mature seeds, raw";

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
                    + "&dataType=Foundation,SR%20Legacy&pageSize=5&api_key="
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

    private Optional<UsdaFood> pick(JsonNode root, List<String> tokens, String queryText) {
        Set<String> asked = Set.copyOf(FoodNameTokens.tokens(queryText, true));
        Set<String> queryWords = Set.copyOf(FoodNameTokens.tokens(queryText, false));
        for (JsonNode f : root.path("foods")) {
            String type = f.path("dataType").asText("");
            if (!type.equals("Foundation") && !type.equals("SR Legacy")) continue;
            String desc = f.path("description").asText("");
            String lower = desc.toLowerCase(Locale.ROOT);
            if (!tokens.stream().allMatch(lower::contains)) continue;
            // first segment must name only what was asked for (prep words ignored): rejects "Rice cakes, ..." for "rice"
            List<String> head = FoodNameTokens.tokens(lower.split(",", 2)[0], true);
            if (head.isEmpty() || !asked.containsAll(head)) continue;
            if (dryForm(lower, queryWords)) continue;
            Double carbs = nutrient(f, CARBS);
            if (carbs == null) continue;
            NutrientValues nv = new NutrientValues(carbs, orZero(nutrient(f, FIBER)),
                    orZero(nutrient(f, PROTEIN)), orZero(nutrient(f, FAT)), orZero(nutrient(f, KCAL)));
            return Optional.of(new UsdaFood(f.path("fdcId").asLong(), desc,
                    f.path("foodCategory").asText(null), nv));
        }
        return Optional.empty();
    }

    /** A dry/uncooked form the query did not ask for ("dry farro" may pick "Farro, pearled, dry, raw"). */
    static boolean dryForm(String lowerDescription, Set<String> queryWords) {
        for (String w : FoodNameTokens.tokens(lowerDescription, false)) {
            if (DRY_FORM_WORDS.contains(w) && !queryWords.contains(w)) return true;
        }
        return lowerDescription.contains(DRY_SEEDS_PHRASE) && !queryWords.contains("raw");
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
