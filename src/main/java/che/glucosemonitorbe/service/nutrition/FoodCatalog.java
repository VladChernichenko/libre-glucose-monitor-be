package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.service.nutrition.catalog.CatalogRow;
import che.glucosemonitorbe.service.nutrition.catalog.FoodCatalogIndex;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Read-only SQLite catalog of per-100 g macros and glycemic index. The file is created from the
 * classpath seed the first time it is missing, then opened so later requests cannot write it.
 *
 * <p>Lookups use an in-memory alias index that also registers English plurals of each stored
 * alias ({@code grape} → {@code grapes}, {@code tomato} → {@code tomatoes}). That is preferred
 * over SQL {@code LIKE}/{@code FTS}: substring search matches the wrong foods (grape juice,
 * grapeseed oil) and is unsafe for carb dosing.
 */
@Component
public class FoodCatalog {

    private final FoodCatalogIndex index;

    @Autowired
    public FoodCatalog(@Value("${app.food-catalog.path:data/food-composition.sqlite}") String path) {
        this(Path.of(path), read("food/schema.sql"), read("food/seed.sql"));
    }

    FoodCatalog(Path db, String schemaSql, String seedSql) {
        try {
            Files.createDirectories(db.toAbsolutePath().getParent() == null
                    ? Path.of(".") : db.toAbsolutePath().getParent());
            if (!Files.exists(db) || Files.size(db) == 0) {
                try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
                    exec(init, schemaSql);
                    exec(init, seedSql);
                }
            }
            try (Connection connection = DriverManager.getConnection(
                    "jdbc:sqlite:file:" + db.toAbsolutePath() + "?mode=ro")) {
                index = FoodCatalogIndex.of(loadRows(connection));
            }
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Could not open the food catalog at " + db, e);
        }
    }

    /**
     * Per-100 g row for an exact alias, a generated plural/singular form, a "with"/"and"/comma
     * segment (vision often returns "barley with onions and meat"), the label's last word, or
     * that word's variants. Null when nothing matches.
     */
    public Match find(String label) {
        return index.find(label);
    }

    /** Alias and plural/singular variants only; no segment or last-word splitting. */
    public Match findExact(String label) {
        return index.findExact(label);
    }

    public Optional<Match> byFoodId(long id) {
        return index.byFoodId(id);
    }

    public List<Match> all() {
        return index.all();
    }

    private static List<CatalogRow> loadRows(Connection connection) throws SQLException {
        String sql = """
                SELECT a.alias, n.id, n.name, n.carbs_100g, n.fiber_100g, n.protein_100g, n.fat_100g,
                       n.kcal_100g, g.gi, g.source, a.typical_serving_g
                FROM food_alias a
                JOIN food_nutrient n ON n.id = a.nutrient_id
                LEFT JOIN gi_reference g ON g.id = a.gi_id
                """;
        List<CatalogRow> rows = new ArrayList<>();
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                double gi = rs.getDouble("gi");
                Double giValue = rs.wasNull() ? null : gi;
                rows.add(new CatalogRow(
                        rs.getLong("id"),
                        rs.getString("alias").toLowerCase(Locale.ROOT).trim(),
                        rs.getString("name"),
                        null,
                        rs.getDouble("carbs_100g"),
                        rs.getDouble("fiber_100g"),
                        rs.getDouble("protein_100g"),
                        rs.getDouble("fat_100g"),
                        rs.getDouble("kcal_100g"),
                        50,
                        null,
                        rs.getDouble("typical_serving_g"),
                        giValue,
                        "legacy",
                        rs.getString("source"),
                        null));
            }
        }
        return rows;
    }

    static List<String> englishPlurals(String alias) {
        return FoodCatalogIndex.englishPlurals(alias);
    }

    private static void exec(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String stmt : sql.split(";")) {
                if (!stmt.isBlank()) st.execute(stmt);
            }
        }
    }

    private static String read(String classpath) {
        try {
            return new ClassPathResource(classpath).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Missing " + classpath, e);
        }
    }

    public record Match(long foodId, String name, String category, double carbs100g,
                        double fiber100g, double protein100g, double fat100g, double kcal100g,
                        Double gi, String giKind, String giSource, String giBorrowedFrom,
                        Double densityGcm3, double typicalServingG) {}
}
