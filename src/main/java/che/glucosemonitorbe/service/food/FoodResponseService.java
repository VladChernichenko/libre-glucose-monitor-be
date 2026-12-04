package che.glucosemonitorbe.service.food;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.FoodFactor;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.AbsorptionModel;
import che.glucosemonitorbe.hovorka.learning.food.FoodFactorBlend;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import che.glucosemonitorbe.repository.UserFoodResponseRepository;
import che.glucosemonitorbe.service.nutrition.FoodCatalog;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Switch C: reads a user's APPLIED per-food factors (current absorption model) and reshapes the
 * Gamma meal kernels of the live forecast with them. Inert unless C, Gamma and nutrition-aware prediction
 * are all on (R15: without nutrition-aware the live forecast carries no food shares).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FoodResponseService {

    private static final long TTL_NANOS = 60_000_000_000L;
    private static final double MAIN_FOOD_FRACTION = 0.6;

    /** The meal's main food when it has an APPLIED factor. */
    public record AppliedFood(long foodId, String label, int cleanMeals, FoodFactor factor) {
    }

    private record Loaded(Map<String, FoodFactor> factors, Map<String, Integer> cleanMeals) {
    }

    private record Cached(long loadedAtNanos, Loaded loaded) {
    }

    private final UserFoodResponseRepository repository;
    private final FeatureToggleConfig toggles;
    private final FoodCatalog foodCatalog;
    private final ObjectMapper objectMapper;

    private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

    private boolean active() {
        return toggles.isPersonalFoodResponseEnabled() && toggles.isGammaAbsorptionEnabled()
                && toggles.isNutritionAwarePredictionEnabled();
    }

    /** APPLIED factors of the current absorption model keyed by food id; empty unless {@link #active()}. */
    public Map<String, FoodFactor> appliedFactors(UUID userId) {
        return active() ? load(userId).factors() : Map.of();
    }

    private Loaded load(UUID userId) {
        long now = System.nanoTime();
        Cached c = cache.get(userId);
        if (c != null && now - c.loadedAtNanos() < TTL_NANOS) {
            return c.loaded();
        }
        String model = AbsorptionModel.of(toggles.isGammaAbsorptionEnabled()).name();
        Map<String, FoodFactor> factors = new HashMap<>();
        Map<String, Integer> clean = new HashMap<>();
        for (UserFoodResponse r : repository.findByUserIdAndStatusAndAbsorptionModel(userId, FoodStatus.APPLIED, model)) {
            String key = String.valueOf(r.getFoodId());
            factors.put(key, new FoodFactor(r.getSpeedScale(), r.getStrengthScale()).clamped());
            clean.put(key, r.getCleanMeals() == null ? 0 : r.getCleanMeals());
        }
        Loaded loaded = new Loaded(Map.copyOf(factors), Map.copyOf(clean));
        cache.put(userId, new Cached(now, loaded));
        return loaded;
    }

    public void invalidate(UUID userId) {
        cache.remove(userId);
    }

    /**
     * Sets each entry's food speed and strength from the blend of its foods' APPLIED factors. Optional for
     * the live forecast: when reading or blending the factors fails, it is logged and every entry is left
     * without factors (all blends are computed before any entry is touched).
     */
    public void applyTo(UUID userId, List<CarbsEntry> entries) {
        List<FoodFactor> blends = new ArrayList<>(entries.size());
        try {
            Map<String, FoodFactor> applied = appliedFactors(userId);
            if (applied.isEmpty()) {
                return;
            }
            for (CarbsEntry e : entries) {
                blends.add(e.getFoodShares() == null ? FoodFactor.NEUTRAL
                        : FoodFactorBlend.blend(e.getFoodShares(), applied::get));
            }
        } catch (RuntimeException ex) {
            log.warn("Personal food factors unavailable for user {} - forecasting without them", userId, ex);
            return;
        }
        for (int i = 0; i < entries.size(); i++) {
            FoodFactor f = blends.get(i);
            if (f != FoodFactor.NEUTRAL) {
                entries.get(i).setFoodSpeedScale(f.speed());
                entries.get(i).setFoodStrengthScale(f.strength());
            }
        }
    }

    /** The main food (at least 60 % of carbs) of a meal, when it has an APPLIED factor. */
    public Optional<AppliedFood> mainAppliedFood(UUID userId, List<NutritionSnapshot.FoodMassBreakdown> foods) {
        if (foods == null || foods.isEmpty()) {
            return Optional.empty();
        }
        NutritionSnapshot snap = new NutritionSnapshot();
        snap.setFoodMassBreakdown(foods);
        Optional<FoodShare> main = FoodShares.main(FoodShares.of(snap), MAIN_FOOD_FRACTION);
        if (main.isEmpty() || !active()) {
            return Optional.empty();
        }
        Loaded loaded = load(userId);
        String key = main.get().foodKey();
        FoodFactor factor = loaded.factors().get(key);
        if (factor == null) {
            return Optional.empty();
        }
        String label = foods.stream()
                .filter(b -> b != null && b.getFoodId() != null && key.equals(String.valueOf(b.getFoodId())))
                .map(NutritionSnapshot.FoodMassBreakdown::getLabel).findFirst().orElse(key);
        return Optional.of(new AppliedFood(Long.parseLong(key), label, loaded.cleanMeals().get(key), factor));
    }

    /**
     * Food shares of a note, for learning: its breakdown, else a single normalized food name that
     * matches the catalog exactly (all the note's carbs), else none. A bad snapshot counts as none.
     */
    public List<FoodShare> sharesOf(Note note) {
        String json = note.getNutritionProfile();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        NutritionSnapshot snap;
        try {
            snap = objectMapper.readValue(json, NutritionSnapshot.class);
        } catch (Exception e) {
            return List.of();
        }
        List<FoodShare> shares = FoodShares.of(snap);
        if (!shares.isEmpty()) {
            return shares;
        }
        List<String> names = snap.getNormalizedFoods();
        Double carbs = note.getCarbs();
        if (names == null || names.size() != 1 || carbs == null || !Double.isFinite(carbs) || carbs <= 0) {
            return List.of();
        }
        FoodCatalog.Match match = foodCatalog.findExact(names.get(0));
        return match == null ? List.of() : new ArrayList<>(List.of(new FoodShare(String.valueOf(match.foodId()), carbs)));
    }
}
