package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog.Match;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Pure, DB-free alias index over {@link CatalogRow}s. Lookups use exact aliases plus generated
 * English plurals/singulars; substring/LIKE search is deliberately avoided because it matches the
 * wrong foods (grape juice, grapeseed oil) and is unsafe for carb dosing.
 *
 * <p>Per food: nutrient = lowest {@code nutrientPriority}; GI = median of {@code measured} rows,
 * else the {@code legacy} value, else the {@code borrowed} value, else null.
 */
public final class FoodCatalogIndex {

    private static final Set<String> IRREGULAR_SAME = Set.of("fish", "sheep", "rice", "bread", "garlic");
    private static final Map<String, String> IRREGULAR_PLURAL = Map.of(
            "leaf", "leaves",
            "loaf", "loaves",
            "potato", "potatoes",
            "tomato", "tomatoes",
            "mango", "mangoes",
            "hero", "heroes"
    );

    private final Map<String, Match> byAlias;
    private final Map<Long, Match> byFood;

    private FoodCatalogIndex(Map<String, Match> byAlias, Map<Long, Match> byFood) {
        this.byAlias = byAlias;
        this.byFood = byFood;
    }

    public static FoodCatalogIndex of(List<CatalogRow> rows) {
        Map<Long, String> names = new HashMap<>();
        Map<String, List<CatalogRow>> perAlias = new LinkedHashMap<>();
        Map<Long, List<CatalogRow>> perFood = new LinkedHashMap<>();
        for (CatalogRow r : rows) {
            names.putIfAbsent(r.foodId(), r.displayName());
            perFood.computeIfAbsent(r.foodId(), k -> new ArrayList<>()).add(r);
            if (r.alias() != null && !r.alias().isBlank()) {
                perAlias.computeIfAbsent(r.alias().toLowerCase(Locale.ROOT).trim(),
                        k -> new ArrayList<>()).add(r);
            }
        }
        Map<Long, Match> foods = new LinkedHashMap<>();
        Map<Long, Integer> foodPriority = new HashMap<>();
        perFood.forEach((id, group) -> {
            foods.put(id, select(group, names));
            foodPriority.put(id, group.stream().mapToInt(CatalogRow::nutrientPriority).min().orElseThrow());
        });
        Map<String, Match> aliasMatches = new LinkedHashMap<>();
        perAlias.forEach((alias, group) -> {
            // Colliding alias: pick one food deterministically (lowest priority, then lowest id).
            long foodId = group.stream().map(CatalogRow::foodId).distinct()
                    .min(Comparator.<Long>comparingInt(foodPriority::get).thenComparingLong(id -> id))
                    .orElseThrow();
            double serving = group.stream().filter(r -> r.foodId() == foodId)
                    .min(Comparator.comparingInt(CatalogRow::nutrientPriority))
                    .orElseThrow().typicalServingG();
            Match f = foods.get(foodId);
            aliasMatches.put(alias, new Match(f.foodId(), f.name(), f.category(), f.carbs100g(),
                    f.fiber100g(), f.protein100g(), f.fat100g(), f.kcal100g(), f.gi(), f.giKind(),
                    f.giSource(), f.giBorrowedFrom(), f.densityGcm3(), serving));
        });
        Map<String, Match> index = new HashMap<>(aliasMatches);
        aliasMatches.forEach((alias, match) -> {
            for (String plural : englishPlurals(alias)) {
                index.putIfAbsent(plural, match);
            }
        });
        return new FoodCatalogIndex(Map.copyOf(index), Map.copyOf(foods));
    }

    /**
     * Per-100 g row for an exact alias, a generated plural/singular form, a "with"/"and"/comma
     * segment (vision often returns "barley with onions and meat"), the label's last word, or
     * that word's variants. Null when nothing matches.
     */
    public Match find(String label) {
        if (label == null || label.isBlank()) return null;
        String key = label.trim().toLowerCase(Locale.ROOT);
        Match hit = lookupVariants(key);
        if (hit != null) return hit;
        for (String part : key.split("\\s*(?:,|;|\\band\\b|\\bwith\\b)\\s*")) {
            String segment = part.trim();
            if (segment.isEmpty() || segment.equals(key)) continue;
            hit = lookupVariants(segment);
            if (hit != null) return hit;
        }
        int space = key.lastIndexOf(' ');
        if (space < 0 || space == key.length() - 1) return null;
        return lookupVariants(key.substring(space + 1));
    }

    /** Alias and plural/singular variants only; no segment or last-word splitting. */
    public Match findExact(String label) {
        if (label == null || label.isBlank()) return null;
        return lookupVariants(label.trim().toLowerCase(Locale.ROOT));
    }

    public Optional<Match> byFoodId(long id) {
        return Optional.ofNullable(byFood.get(id));
    }

    public List<Match> all() {
        return List.copyOf(byFood.values());
    }

    private Match lookupVariants(String alias) {
        Match exact = byAlias.get(alias);
        if (exact != null) return exact;
        for (String form : singularForms(alias)) {
            Match m = byAlias.get(form);
            if (m != null) return m;
        }
        return null;
    }

    private static Match select(List<CatalogRow> group, Map<Long, String> names) {
        CatalogRow n = group.stream()
                .min(Comparator.comparingInt(CatalogRow::nutrientPriority)).orElseThrow();
        List<Double> measured = group.stream()
                .filter(r -> r.gi() != null && "measured".equals(r.giKind()))
                .map(CatalogRow::gi).sorted().toList();
        Double gi = null;
        String kind = null;
        String source = null;
        String borrowedFrom = null;
        if (!measured.isEmpty()) {
            int m = measured.size();
            gi = m % 2 == 1 ? measured.get(m / 2) : (measured.get(m / 2 - 1) + measured.get(m / 2)) / 2.0;
            kind = "measured";
            source = group.stream().filter(r -> r.gi() != null && "measured".equals(r.giKind()))
                    .map(CatalogRow::giSource).filter(s -> s != null).findFirst().orElse(null);
        } else {
            CatalogRow pick = firstOfKind(group, "legacy");
            if (pick == null) pick = firstOfKind(group, "borrowed");
            if (pick == null) pick = firstOfKind(group, "estimated"); // LLM guess: last resort
            if (pick != null) {
                gi = pick.gi();
                kind = pick.giKind();
                source = pick.giSource();
                if ("borrowed".equals(kind) && pick.giBorrowedFromFoodId() != null) {
                    borrowedFrom = names.get(pick.giBorrowedFromFoodId());
                }
            }
        }
        return new Match(n.foodId(), n.displayName(), n.category(), n.carbs100g(), n.fiber100g(),
                n.protein100g(), n.fat100g(), n.kcal100g(), gi, kind, source, borrowedFrom,
                n.densityGcm3(), n.typicalServingG());
    }

    private static CatalogRow firstOfKind(List<CatalogRow> group, String kind) {
        return group.stream().filter(r -> r.gi() != null && kind.equals(r.giKind()))
                .findFirst().orElse(null);
    }

    /**
     * English plural candidates for a catalog alias (single token or last word of a phrase).
     * Empty when the alias already looks plural.
     */
    public static List<String> englishPlurals(String alias) {
        if (alias == null || alias.isBlank()) return List.of();
        String key = alias.trim().toLowerCase(Locale.ROOT);
        int space = key.lastIndexOf(' ');
        if (space >= 0) {
            String head = key.substring(0, space + 1);
            List<String> out = new ArrayList<>();
            for (String p : englishPlurals(key.substring(space + 1))) {
                out.add(head + p);
            }
            return out;
        }
        if (alreadyPlural(key) || IRREGULAR_SAME.contains(key)) return List.of();
        String irregular = IRREGULAR_PLURAL.get(key);
        if (irregular != null) return List.of(irregular);

        int n = key.length();
        if (n >= 2 && key.endsWith("y") && isConsonant(key.charAt(n - 2))) {
            return List.of(key.substring(0, n - 1) + "ies");
        }
        if (key.endsWith("o") && n > 2) {
            return List.of(key + "es");
        }
        if (key.endsWith("s") || key.endsWith("x") || key.endsWith("z")
                || key.endsWith("ch") || key.endsWith("sh")) {
            return List.of(key + "es");
        }
        return List.of(key + "s");
    }

    /** Conservative English singular candidates (query to catalog). */
    public static List<String> singularForms(String alias) {
        if (alias == null || alias.length() < 3) return List.of();
        List<String> forms = new ArrayList<>(3);
        if (alias.endsWith("ies") && alias.length() > 4) {
            forms.add(alias.substring(0, alias.length() - 3) + "y");
        }
        if (alias.endsWith("ves") && alias.length() > 4) {
            forms.add(alias.substring(0, alias.length() - 3) + "f");
            forms.add(alias.substring(0, alias.length() - 3) + "fe");
        }
        if (alias.endsWith("oes") && alias.length() > 4) {
            forms.add(alias.substring(0, alias.length() - 2));
        } else if (alias.endsWith("es") && alias.length() > 4
                && !alias.endsWith("sses") && !alias.endsWith("oes")) {
            forms.add(alias.substring(0, alias.length() - 2));
            forms.add(alias.substring(0, alias.length() - 1));
        } else if (alias.endsWith("s") && !alias.endsWith("ss")) {
            forms.add(alias.substring(0, alias.length() - 1));
        }
        return forms;
    }

    private static boolean alreadyPlural(String alias) {
        if (alias.endsWith("ies") || alias.endsWith("oes") || alias.endsWith("ves")) return true;
        if (alias.endsWith("sses") || alias.endsWith("ches") || alias.endsWith("shes")) return true;
        // olives, grapes, fries, peas, beans, chips, tarts - but not asparagus/hummus (...us/...is)
        return alias.endsWith("s") && !alias.endsWith("us") && !alias.endsWith("is") && !alias.endsWith("ss");
    }

    private static boolean isConsonant(char c) {
        return "bcdfghjklmnpqrstvwxz".indexOf(Character.toLowerCase(c)) >= 0;
    }
}
