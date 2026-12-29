package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.dto.OFFProductDto;
import che.glucosemonitorbe.service.nutrition.catalog.CatalogEnrichmentService;
import che.glucosemonitorbe.service.nutrition.catalog.FoodNameTokens;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The only place a food name becomes carbohydrate, fat, protein, fiber, glycemic index and
 * glycemic load. Grams scale the per-100 g catalog row. Glycemic load is
 * {@code GI × max(0, carbs − fiber) / 100} and is not stored in the catalog.
 *
 * <p>Lookup order per item: the Postgres-backed {@link FoodCatalog} (in-memory index, includes GI)
 * → on miss, {@link CatalogEnrichmentService} (USDA, written into the catalog) → {@link OpenFoodFactsService}
 * barcode or name search → {@code toNutritionSnapshot}. OFF is optional (absent when Mongo-backed
 * OFF is disabled) → {@link LearnedFoods} model estimate. A person's own product, and numbers from a
 * label or typed by them, come before all of these. Live enrichment runs only for named foods (photo items, typed ingredients),
 * never for words that appear only in a free-text note comment.
 */
@Slf4j
@Service
public class FoodCompositionService {

    private static final Pattern GRAMS = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*g\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern LETTERS = Pattern.compile("[\\p{L}]{3,}");
    /** EAN-8 / UPC-A / EAN-13 / GTIN-14 style codes typed as the food "name". */
    private static final Pattern BARCODE = Pattern.compile("^\\d{8,14}$");
    /** One wall-clock budget per compose call, shared by every item that needs live enrichment. */
    private static final Duration ENRICHMENT_BUDGET = Duration.ofSeconds(3);
    private static final int OFF_SEARCH_LIMIT = 5;
    /** Carbs/protein/fat/fiber per 100 g cannot exceed the portion mass itself. */
    private static final double MAX_MACRO_100G = 100.0;
    /** An LLM GI estimate is clamped to this plausible range. */
    static final double MIN_ESTIMATED_GI = 20;
    static final double MAX_ESTIMATED_GI = 100;
    /** The meal GI needs items with a GI to hold at least this share of the meal's carbs; else none. */
    static final double MIN_GI_CARB_COVERAGE = 0.5;

    private final FoodCatalog catalog;
    private final GlycemicPatternMatchingService patterns;
    private final OpenFoodFactsService openFoodFacts;
    private final CatalogEnrichmentService enrichment;
    private final LearnedFoods learned;

    @Autowired
    public FoodCompositionService(FoodCatalog catalog, GlycemicPatternMatchingService patterns,
                                  @Autowired(required = false) OpenFoodFactsService openFoodFacts,
                                  @Autowired(required = false) CatalogEnrichmentService enrichment,
                                  @Autowired(required = false) LearnedFoods learned) {
        this.catalog = catalog;
        this.patterns = patterns;
        this.openFoodFacts = openFoodFacts;
        this.enrichment = enrichment;
        this.learned = learned;
    }

    /** Test seam without learned foods. */
    FoodCompositionService(FoodCatalog catalog, GlycemicPatternMatchingService patterns,
                           OpenFoodFactsService openFoodFacts, CatalogEnrichmentService enrichment) {
        this(catalog, patterns, openFoodFacts, enrichment, null);
    }

    /** Test seam without enrichment. */
    FoodCompositionService(FoodCatalog catalog, GlycemicPatternMatchingService patterns,
                           OpenFoodFactsService openFoodFacts) {
        this(catalog, patterns, openFoodFacts, null, null);
    }

    /** Test seam without OFF. */
    FoodCompositionService(FoodCatalog catalog, GlycemicPatternMatchingService patterns) {
        this(catalog, patterns, null, null, null);
    }

    public NutritionSnapshot compose(List<FoodPortion> items) {
        return compose(null, items, Set.of());
    }

    /** As {@link #compose(List)}, with the person's own products and stated numbers applied to them. */
    public NutritionSnapshot compose(UUID userId, List<FoodPortion> items) {
        return compose(userId, items, Set.of());
    }

    /** {@code noEnrichKeys}: lowercase trimmed names that may match the catalog or OFF but are never sent to USDA. */
    private NutritionSnapshot compose(UUID userId, List<FoodPortion> items, Set<String> noEnrichKeys) {
        double carbs = 0, fiber = 0, protein = 0, fat = 0;
        double giWeighted = 0, giWeight = 0;
        boolean anyCatalog = false;
        boolean anyOff = false;
        boolean anyOwn = false;
        boolean anyLlm = false;
        boolean estimated = false;
        List<String> names = new ArrayList<>();
        List<String> borrowed = new ArrayList<>();
        List<String> inexact = new ArrayList<>();
        Map<Long, Double> estimates = new LinkedHashMap<>();
        List<NutritionSnapshot.FoodMassBreakdown> breakdown = new ArrayList<>();
        CatalogEnrichmentService.Deadline deadline = CatalogEnrichmentService.Deadline.in(ENRICHMENT_BUDGET);
        List<FoodPortion> merged = merge(items);
        if (unreadable(userId, merged)) return unreadableLabel(merged);
        List<String> labelNotes = new ArrayList<>();
        for (FoodPortion item : merged) {
            boolean enrichable = !noEnrichKeys.contains(key(item.name()));
            boolean stated = learned != null && item.stated() != null && !item.stated().isEmpty();
            FoodCatalog.Match match = null;
            boolean guessed = false;
            if (stated) {
                match = learned.stated(userId, item, catalog.findExact(item.name()));
            } else if (learned != null) {
                match = learned.own(userId, item.name()).orElse(null);
            }
            boolean own = match != null;
            if (own) labelNotes.add(LabelNote.of(item.stated(), match));
            if (match == null) {
                // exact name (plural-aware) → USDA → guess from part of the name → OFF → model. The guess
                // comes after USDA because it can be a different food: "dried apricots" → apricot is
                // 11 g carbs, not 63 g.
                match = catalog.findExact(item.name());
                if (match == null && enrichment != null && enrichable) {
                    match = enrichment.enrich(item.name(), deadline).orElse(null);
                }
                if (match == null) {
                    match = catalog.find(item.name());
                    guessed = match != null;
                }
            }
            NutritionSnapshot off = match == null ? resolveOff(item) : null;
            if (match == null && off == null && learned != null && enrichable) {
                match = learned.estimate(item.name()).orElse(null);
            }
            boolean unweighed = item.grams() <= 0
                    || (item.massEstimated() && item.grams() == FoodPortion.ASSUMED_PORTION_G);
            if (match != null && match.typicalServingG() > 0 && unweighed
                    && (own || LearnedFoods.ESTIMATE_CATEGORY.equals(match.category()))) {
                // a packaged product's own weight beats the assumed portion
                item = new FoodPortion(item.name(), match.typicalServingG(), true, item.giEstimate(),
                        item.stated());
            }
            names.add(shown(item));
            if (match != null) {
                boolean llm = LearnedFoods.ESTIMATE_CATEGORY.equals(match.category());
                anyOwn |= own;
                anyLlm |= llm;
                anyCatalog |= !own && !llm;
                estimated |= llm;
                double grams = item.grams() > 0 ? item.grams() : match.typicalServingG();
                boolean usedTypical = item.grams() <= 0 || item.massEstimated();
                estimated |= usedTypical || guessed;
                if (guessed) {
                    inexact.add(item.name().trim() + " → " + match.name());
                }
                double scale = grams / 100.0;
                double itemCarbs = match.carbs100g() * scale;
                carbs += itemCarbs;
                fiber += match.fiber100g() * scale;
                protein += match.protein100g() * scale;
                fat += match.fat100g() * scale;
                boolean untraceable = "borrowed".equals(match.giKind()) && match.giBorrowedFrom() == null;
                if ("borrowed".equals(match.giKind()) && !untraceable) {
                    borrowed.add(match.name() + " \u2190 " + match.giBorrowedFrom());
                }
                Double itemGi = untraceable ? null : match.gi();
                if (itemGi == null) {
                    // no measured/legacy/borrowed (or earlier estimated) GI: the photo model's guess, cached
                    itemGi = plausibleEstimate(item.giEstimate());
                    if (itemGi != null && match.foodId() >= 0) estimates.putIfAbsent(match.foodId(), itemGi);
                }
                if (itemGi != null && itemCarbs > 0) {
                    giWeighted += itemGi * itemCarbs;
                    giWeight += itemCarbs;
                }
                // the catalog id is kept only for an exact or USDA match; a guessed match may be another food
                breakdown.add(NutritionSnapshot.FoodMassBreakdown.builder()
                        .label(shown(item)).massG(grams > 0 ? grams : null).carbs(itemCarbs)
                        .fat(match.fat100g() * scale).protein(match.protein100g() * scale)
                        .fiber(match.fiber100g() * scale).gi(itemGi != null ? itemGi : 0)
                        .foodId(guessed || match.foodId() < 0 ? null : match.foodId()).build());
                continue;
            }
            if (off == null) {
                breakdown.add(NutritionSnapshot.FoodMassBreakdown.builder()
                        .label(shown(item)).massG(item.grams() > 0 ? item.grams() : null).build());
                continue;
            }
            anyOff = true;
            estimated |= item.grams() <= 0 || item.massEstimated()
                    || Boolean.TRUE.equals(off.getMassEstimated());
            double itemCarbs = nz(off.getTotalCarbs());
            carbs += itemCarbs;
            fiber += nz(off.getFiber());
            protein += nz(off.getProtein());
            fat += nz(off.getFat());
            Double offGi = off.getEstimatedGi() != null ? off.getEstimatedGi() : plausibleEstimate(item.giEstimate());
            if (offGi != null && itemCarbs > 0) {
                giWeighted += offGi * itemCarbs;
                giWeight += itemCarbs;
            }
            breakdown.add(NutritionSnapshot.FoodMassBreakdown.builder()
                    .label(shown(item)).massG(item.grams() > 0 ? item.grams() : null).carbs(itemCarbs)
                    .fat(nz(off.getFat())).protein(nz(off.getProtein())).fiber(nz(off.getFiber()))
                    .gi(offGi != null ? offGi : 0)
                    .offProductName(off.getNormalizedFoods() == null || off.getNormalizedFoods().isEmpty()
                            ? null : off.getNormalizedFoods().get(0))
                    .build());
        }
        cacheEstimates(estimates);
        boolean any = anyCatalog || anyOff || anyOwn || anyLlm;
        // Carb-weighted over the items that have a GI, and only when they hold most of the carbs: 0.6 g of
        // parsley (GI 5) set a 38.5 g spaghetti meal's GI when nothing else had one (2026-11-29).
        Double gi = giWeight > 0 && giWeight >= MIN_GI_CARB_COVERAGE * carbs
                ? round1(giWeighted / giWeight) : null;
        Double gl = gi == null ? null : round1(gi * Math.max(0, carbs - fiber) / 100.0);
        NutritionSnapshot snapshot = NutritionSnapshot.builder()
                .absorptionMode(gi != null ? "GI_GL_ENHANCED" : "DEFAULT_DECAY")
                .source(source(anyCatalog, anyOff, anyOwn, anyLlm))
                .confidence(any ? (estimated ? 0.45 : (anyOff && !anyCatalog ? 0.55 : 0.75)) : 0.2)
                .totalCarbs(round1(carbs))
                .fiber(round1(fiber))
                .protein(round1(protein))
                .fat(round1(fat))
                .estimatedGi(gi)
                .glycemicLoad(gl)
                .massEstimated(estimated)
                .normalizedFoods(names)
                .labelNote(labelNotes.isEmpty() ? null : String.join("\n", labelNotes))
                .foodMassBreakdown(breakdown)
                .giBorrowedFoods(borrowed)
                .inexactMatches(inexact)
                .build();
        return patterns.enrich(snapshot);
    }

    /**
     * Text such as "rice 150 g" or a typed note. A logged carb gram number, with no portion in the
     * text, stays the carbohydrate total and only scales the catalog so the index still applies.
     * Text with no food name does not invent a meal.
     */
    public NutritionSnapshot composeFromText(String detailed, String comment, Double fallbackCarbs) {
        return composeFromText(null, detailed, comment, fallbackCarbs);
    }

    public NutritionSnapshot composeFromText(UUID userId, String detailed, String comment, Double fallbackCarbs) {
        String text = ((detailed != null ? detailed : "") + " " + (comment != null ? comment : "")).trim();
        double loggedCarbs = fallbackCarbs != null ? Math.max(0, fallbackCarbs) : 0;
        if (!LETTERS.matcher(text).find()) {
            return manualCarbs(loggedCarbs);
        }
        List<FoodPortion> portions = new ArrayList<>();
        boolean anyGrams = parsePortions(detailed, portions);
        Set<String> enrichable = new HashSet<>();
        portions.forEach(p -> enrichable.add(key(p.name())));
        // a free-text comment may still match the catalog or OFF, but is never sent to USDA or logged as a miss
        int fromComment = portions.size();
        anyGrams |= parsePortions(comment, portions);
        Set<String> commentOnly = new HashSet<>();
        for (FoodPortion p : portions.subList(fromComment, portions.size())) {
            if (!enrichable.contains(key(p.name()))) commentOnly.add(key(p.name()));
        }
        if (portions.isEmpty()) return manualCarbs(loggedCarbs);
        NutritionSnapshot snapshot = compose(userId, portions, commentOnly);
        if (!anyGrams && loggedCarbs > 0 && snapshot.getTotalCarbs() != null && snapshot.getTotalCarbs() > 0) {
            double factor = loggedCarbs / snapshot.getTotalCarbs();
            snapshot.setTotalCarbs(round1(loggedCarbs));
            snapshot.setFiber(round1(nz(snapshot.getFiber()) * factor));
            snapshot.setProtein(round1(nz(snapshot.getProtein()) * factor));
            snapshot.setFat(round1(nz(snapshot.getFat()) * factor));
            if (snapshot.getEstimatedGi() != null) {
                double avail = Math.max(0, snapshot.getTotalCarbs() - nz(snapshot.getFiber()));
                snapshot.setGlycemicLoad(round1(snapshot.getEstimatedGi() * avail / 100.0));
            }
        }
        return snapshot;
    }

    /** Adds one portion per comma / ";" / "and" / "with" segment; returns whether any had grams. */
    private static boolean parsePortions(String text, List<FoodPortion> out) {
        if (text == null || text.isBlank()) return false;
        boolean anyGrams = false;
        for (String segment : text.split("(?i)\\s*(?:,|;|\\band\\b|\\bwith\\b)\\s*")) {
            String part = segment.trim();
            if (part.isBlank() || !LETTERS.matcher(part).find()) continue;
            Matcher grams = GRAMS.matcher(part);
            if (grams.find()) {
                anyGrams = true;
                double g = Double.parseDouble(grams.group(1));
                String name = grams.replaceAll(" ").replaceAll("\\s+", " ").trim();
                out.add(new FoodPortion(name, g, false));
            } else {
                out.add(new FoodPortion(part, 0, true));
            }
        }
        return anyGrams;
    }

    private static String key(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private NutritionSnapshot resolveOff(FoodPortion item) {
        if (openFoodFacts == null || item.name() == null) return null;
        String key = item.name().trim();
        if (key.isEmpty()) return null;
        try {
            Optional<OFFProductDto> product;
            if (BARCODE.matcher(key).matches()) {
                product = openFoodFacts.lookupByBarcode(key).filter(FoodCompositionService::plausibleNutriments);
            } else {
                product = firstUsable(key, openFoodFacts.searchProducts(key, OFF_SEARCH_LIMIT));
            }
            if (product.isEmpty()) return null;
            OFFProductDto p = product.get();
            double grams = item.grams() > 0 ? item.grams()
                    : (p.getServingQuantityG() != null && p.getServingQuantityG() > 0
                    ? p.getServingQuantityG() : 100.0);
            NutritionSnapshot snap = openFoodFacts.toNutritionSnapshot(p, grams);
            if (!plausiblePortion(snap, grams)) {
                log.warn("Open Food Facts hit rejected for '{}': carbs {} g in {} g portion",
                        FoodNameTokens.loggable(key), snap.getTotalCarbs(), grams);
                return null;
            }
            if (item.grams() <= 0 || item.massEstimated()) {
                snap.setMassEstimated(true);
            }
            return snap;
        } catch (RuntimeException e) {
            log.warn("Open Food Facts fallback failed for '{}': {}", FoodNameTokens.loggable(key),
                    FoodNameTokens.loggable(e.getMessage()));
            return null;
        }
    }

    /**
     * Prefer a search hit whose name mentions the query; skip rows with impossible per-100 g macros
     * (e.g. 385 g carbs / 100 g → 770 g carbs in a 200 g portion).
     */
    static Optional<OFFProductDto> firstUsable(String query, List<OFFProductDto> products) {
        if (products == null || products.isEmpty()) return Optional.empty();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        Optional<OFFProductDto> named = Optional.empty();
        for (OFFProductDto p : products) {
            if (!plausibleNutriments(p)) continue;
            if (named.isEmpty() && nameMentions(p, q)) named = Optional.of(p);
        }
        if (named.isPresent()) return named;
        for (OFFProductDto p : products) {
            if (plausibleNutriments(p)) return Optional.of(p);
        }
        return Optional.empty();
    }

    static boolean plausibleNutriments(OFFProductDto p) {
        if (p == null || p.getNutriments() == null) return false;
        OFFProductDto.Nutriments n = p.getNutriments();
        if (n.getCarbohydrates100g() == null && n.getProteins100g() == null && n.getFat100g() == null) {
            return false;
        }
        return within100(n.getCarbohydrates100g()) && within100(n.getProteins100g())
                && within100(n.getFat100g()) && within100(n.getFiber100g());
    }

    /** Scaled macros cannot exceed the edible mass (with a tiny rounding slack). */
    static boolean plausiblePortion(NutritionSnapshot snap, double grams) {
        if (snap == null || grams <= 0) return false;
        double limit = grams * 1.05;
        return nz(snap.getTotalCarbs()) <= limit
                && nz(snap.getProtein()) <= limit
                && nz(snap.getFat()) <= limit
                && nz(snap.getFiber()) <= limit;
    }

    private static boolean within100(Double v) {
        return v == null || (Double.isFinite(v) && v >= 0 && v <= MAX_MACRO_100G);
    }

    private static boolean nameMentions(OFFProductDto p, String query) {
        if (query.isEmpty() || p.getProductName() == null) return false;
        return p.getProductName().toLowerCase(Locale.ROOT).contains(query);
    }

    /** The photo model's GI guess clamped to [20, 100]; null when absent, zero or not a number. */
    static Double plausibleEstimate(Double gi) {
        if (gi == null || !Double.isFinite(gi) || gi <= 0) return null;
        return Math.max(MIN_ESTIMATED_GI, Math.min(MAX_ESTIMATED_GI, gi));
    }

    /** Caching never fails the meal: the estimate is still used for this compose. */
    private void cacheEstimates(Map<Long, Double> estimates) {
        if (estimates.isEmpty()) return;
        try {
            catalog.cacheEstimatedGi(estimates);
        } catch (RuntimeException e) {
            log.warn("Could not cache {} estimated GI value(s): {}", estimates.size(), e.toString());
        }
    }

    /** A label that could not be read, for a product not saved before: nothing is guessed. */
    private boolean unreadable(UUID userId, List<FoodPortion> items) {
        return items.stream().anyMatch(i -> i.stated() == StatedNutrition.UNREADABLE
                && (learned == null || learned.own(userId, i.name()).isEmpty()));
    }

    private static NutritionSnapshot unreadableLabel(List<FoodPortion> items) {
        return NutritionSnapshot.builder().source(NutritionSnapshot.UNREADABLE_LABEL)
                .normalizedFoods(items.stream().map(FoodCompositionService::shown).toList())
                .confidence(0.0).build();
    }

    private static String source(boolean catalog, boolean off, boolean own, boolean llm) {
        if ((catalog ? 1 : 0) + (off ? 1 : 0) + (own ? 1 : 0) + (llm ? 1 : 0) > 1) return "MIXED";
        if (own) return "USER_FOOD";
        if (llm) return "LLM_ESTIMATE";
        if (off) return "OPEN_FOOD_FACTS";
        if (catalog) return "FOOD_CATALOG";
        return "UNMATCHED";
    }

    private static List<FoodPortion> merge(List<FoodPortion> items) {
        Map<String, FoodPortion> byName = new LinkedHashMap<>();
        if (items == null) return List.of();
        for (FoodPortion item : items) {
            if (item == null || item.name() == null || item.name().isBlank()) continue;
            String key = key(item.name());
            FoodPortion prior = byName.get(key);
            if (prior == null) {
                byName.put(key, new FoodPortion(item.name().trim(), Math.max(0, item.grams()), item.massEstimated(),
                        item.giEstimate(), item.stated()));
            } else {
                byName.put(key, new FoodPortion(prior.name(), prior.grams() + Math.max(0, item.grams()),
                        prior.massEstimated() || item.massEstimated(),
                        prior.giEstimate() != null ? prior.giEstimate() : item.giEstimate(),
                        prior.stated() != null ? prior.stated() : item.stated()));
            }
        }
        return List.copyOf(byName.values());
    }

    private static String shown(FoodPortion item) {
        if (item.grams() <= 0) return item.name();
        double rounded = Math.round(item.grams() * 10.0) / 10.0;
        String grams = rounded == Math.rint(rounded) ? String.valueOf((long) rounded) : String.valueOf(rounded);
        return item.name() + " " + grams + " g";
    }

    private static NutritionSnapshot manualCarbs(double carbs) {
        return NutritionSnapshot.builder()
                .absorptionMode("DEFAULT_DECAY")
                .source("MANUAL_CARBS")
                .confidence(1.0)
                .totalCarbs(round1(carbs))
                .fiber(0.0)
                .protein(0.0)
                .fat(0.0)
                .estimatedGi(null)
                .glycemicLoad(null)
                .massEstimated(false)
                .normalizedFoods(List.of())
                .build();
    }

    private static double nz(Double v) {
        return v == null ? 0 : v;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
