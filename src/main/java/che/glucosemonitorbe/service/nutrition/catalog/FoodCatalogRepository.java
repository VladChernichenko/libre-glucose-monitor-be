package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.catalog.sydney.SydneyGiRow;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;

/** JDBC access to the food catalog tables (see V26__food_catalog.sql). */
@Repository
public class FoodCatalogRepository {

    private static final String LOAD_ALL = """
            SELECT f.id, lower(trim(a.alias)) AS alias,
                   CASE WHEN EXISTS (SELECT 1 FROM food_alias x
                                     WHERE x.food_id = f.id AND lower(trim(x.alias)) = f.canonical_name)
                        THEN f.canonical_name
                        ELSE (SELECT min(lower(trim(x.alias))) FROM food_alias x WHERE x.food_id = f.id)
                   END AS display_name,
                   f.category, n.carbs_100g, n.fiber_100g, n.protein_100g, n.fat_100g, n.kcal_100g,
                   n.priority, f.density_g_cm3, f.typical_serving_g,
                   g.gi, g.kind, g.gi_source, g.borrowed_from_food_id
            FROM food f
            JOIN food_alias a ON a.food_id = f.id
            JOIN food_nutrient n ON n.food_id = f.id
            LEFT JOIN food_gi g ON g.food_id = f.id
            """;

    private final JdbcTemplate jdbc;

    public FoodCatalogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One row per alias x nutrient row x GI row; foods without a GI row still appear (gi null). */
    public List<CatalogRow> loadAll() {
        return jdbc.query(LOAD_ALL, (rs, i) -> {
            double gi = rs.getDouble("gi");
            Double giValue = rs.wasNull() ? null : gi;
            double density = rs.getDouble("density_g_cm3");
            Double densityValue = rs.wasNull() ? null : density;
            long borrowed = rs.getLong("borrowed_from_food_id");
            Long borrowedValue = rs.wasNull() ? null : borrowed;
            return new CatalogRow(
                    rs.getLong("id"),
                    rs.getString("alias"),
                    rs.getString("display_name"),
                    rs.getString("category"),
                    rs.getDouble("carbs_100g"),
                    rs.getDouble("fiber_100g"),
                    rs.getDouble("protein_100g"),
                    rs.getDouble("fat_100g"),
                    rs.getDouble("kcal_100g"),
                    rs.getInt("priority"),
                    densityValue,
                    rs.getDouble("typical_serving_g"),
                    giValue,
                    rs.getString("kind"),
                    rs.getString("gi_source"),
                    borrowedValue);
        });
    }

    /** Inserts the food (and its display alias) unless the canonical name exists; returns its id. */
    public long insertFood(String canonicalName, String displayAlias, String category,
                           double typicalServingG) {
        String name = normalize(canonicalName);
        jdbc.update("""
                INSERT INTO food (canonical_name, category, typical_serving_g) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING""", name, category, typicalServingG);
        Long id = jdbc.queryForObject("SELECT id FROM food WHERE canonical_name = ?", Long.class, name);
        addAlias(displayAlias, id);
        return id;
    }

    public void insertNutrient(long foodId, NutrientValues v, String source, String sourceRef,
                               int priority) {
        jdbc.update("""
                INSERT INTO food_nutrient (food_id, carbs_100g, fiber_100g, protein_100g, fat_100g,
                                           kcal_100g, source, source_ref, priority)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING""",
                foodId, v.carbs100g(), v.fiber100g(), v.protein100g(), v.fat100g(), v.kcal100g(),
                source, sourceRef, priority);
    }

    public void insertGi(long foodId, double gi, String giSource, String sourceRef, String kind,
                         Long borrowedFromFoodId) {
        if (sourceRef == null || sourceRef.isBlank()) {
            // NULLs never collide in uq_food_gi_source_ref_food, so repeats would duplicate rows.
            throw new IllegalArgumentException("sourceRef is required for a GI row");
        }
        jdbc.update("""
                INSERT INTO food_gi (food_id, gi, gi_source, source_ref, kind, borrowed_from_food_id)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING""",
                foodId, gi, giSource, sourceRef, kind, borrowedFromFoodId);
    }

    public void upsertStaging(SydneyGiRow row, String source) {
        jdbc.update("""
                INSERT INTO food_gi_staging (source, source_ref, name, gi, gl, serve_g, carbs_per_serve, country)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING""",
                source, row.foodId(), row.name(), row.gi(), row.gl(), row.serveG(),
                row.carbsPerServe(), row.country());
    }

    public void markStagingMatched(String source, String sourceRef, long foodId) {
        jdbc.update("UPDATE food_gi_staging SET matched_food_id = ? WHERE source = ? AND source_ref = ?",
                foodId, source, sourceRef);
    }

    public boolean hasGi(long foodId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM food_gi WHERE food_id = ?)", Boolean.class, foodId));
    }

    /** Drops borrowed GI rows of a food once a measured value exists; returns rows removed. */
    public int deleteBorrowedGi(long foodId) {
        return jdbc.update("DELETE FROM food_gi WHERE food_id = ? AND kind = 'borrowed'", foodId);
    }

    public void addAlias(String alias, long foodId) {
        jdbc.update("INSERT INTO food_alias (alias, food_id) VALUES (?, ?) ON CONFLICT DO NOTHING",
                normalize(alias), foodId);
    }

    /** Counts one failed enrichment attempt for a name. */
    public void recordMiss(String name) {
        String key = normalize(name);
        jdbc.update("INSERT INTO food_lookup_miss (name, attempts) VALUES (?, 0) ON CONFLICT DO NOTHING", key);
        jdbc.update("UPDATE food_lookup_miss SET attempts = attempts + 1, last_tried = now() WHERE name = ?",
                key);
    }

    /** Remembers a name that was never sent to USDA (lookups disabled or out of time): attempts stay as they are. */
    public void recordUntriedMiss(String name) {
        jdbc.update("INSERT INTO food_lookup_miss (name, attempts) VALUES (?, 0) ON CONFLICT DO NOTHING",
                normalize(name));
    }

    public void resolveMiss(String name, long foodId) {
        jdbc.update("UPDATE food_lookup_miss SET resolved_food_id = ? WHERE name = ?",
                foodId, normalize(name));
    }

    /** Unresolved misses tried fewer than {@code maxAttempts} times, least recently tried first. */
    public List<String> pendingMisses(int maxAttempts, int limit) {
        return jdbc.queryForList("""
                SELECT name FROM food_lookup_miss
                WHERE resolved_food_id IS NULL AND attempts < ?
                ORDER BY last_tried LIMIT ?""", String.class, maxAttempts, limit);
    }

    /** Swaps a food's borrowed GI rows for one borrowed from the given donor. */
    @Transactional
    public void replaceBorrowedGi(long foodId, double gi, long donorFoodId) {
        deleteBorrowedGi(foodId);
        insertGi(foodId, gi, "borrowed-from:" + donorFoodId, String.valueOf(donorFoodId), "borrowed",
                donorFoodId);
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).trim();
    }
}
