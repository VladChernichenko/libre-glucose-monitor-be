package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog.Match;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Picks a donor food whose measured/legacy GI a food without one may borrow. Name-token Jaccard
 * similarity (preparation words ignored) with a small same-category bonus; no donor when nothing
 * is similar enough, so a GI is never invented.
 */
public final class BorrowedGiResolver {

    static final double MIN_SCORE = 0.5;
    private static final double CATEGORY_BONUS = 0.1;

    private BorrowedGiResolver() {}

    public static Optional<Match> findDonor(String canonicalName, String category, List<Match> candidates) {
        Set<String> target = new HashSet<>(FoodNameTokens.tokens(canonicalName, true));
        if (target.isEmpty() || candidates == null) return Optional.empty();
        Match best = null;
        double bestScore = 0;
        for (Match c : candidates) {
            if (c == null || c.gi() == null || !isTrusted(c.giKind())) continue;
            double score = jaccard(target, new HashSet<>(FoodNameTokens.tokens(c.name(), true)));
            if (category != null && c.category() != null && category.equals(c.category())) {
                score += CATEGORY_BONUS;
            }
            if (score < MIN_SCORE) continue;
            if (best == null || score > bestScore + 1e-9
                    || (Math.abs(score - bestScore) <= 1e-9 && c.foodId() < best.foodId())) {
                best = c;
                bestScore = score;
            }
        }
        return Optional.ofNullable(best);
    }

    private static boolean isTrusted(String kind) {
        return "measured".equals(kind) || "legacy".equals(kind);
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return (double) inter.size() / union.size();
    }
}
