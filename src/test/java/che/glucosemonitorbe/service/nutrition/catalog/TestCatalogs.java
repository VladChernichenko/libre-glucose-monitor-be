package che.glucosemonitorbe.service.nutrition.catalog;

import che.glucosemonitorbe.service.nutrition.FoodCatalog;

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

/** Test helper: builds a {@link FoodCatalog} from the legacy SQLite seed kept in test resources. */
public final class TestCatalogs {

    private TestCatalogs() {
    }

    public static FoodCatalog fromLegacySeed() {
        try {
            Path db = Files.createTempFile("food-seed", ".sqlite");
            db.toFile().deleteOnExit();
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
                exec(c, read("/food/schema.sql"));
                exec(c, read("/food/seed.sql"));
                return new FoodCatalog(FoodCatalogIndex.of(loadRows(c)));
            }
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Could not load the legacy food seed", e);
        }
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
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                double gi = rs.getDouble("gi");
                Double giValue = rs.wasNull() ? null : gi;
                rows.add(new CatalogRow(rs.getLong("id"),
                        rs.getString("alias").toLowerCase(Locale.ROOT).trim(),
                        rs.getString("name"), null,
                        rs.getDouble("carbs_100g"), rs.getDouble("fiber_100g"),
                        rs.getDouble("protein_100g"), rs.getDouble("fat_100g"),
                        rs.getDouble("kcal_100g"), 50, null, rs.getDouble("typical_serving_g"),
                        giValue, "legacy", rs.getString("source"), null));
            }
        }
        return rows;
    }

    private static void exec(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String stmt : sql.split(";")) {
                if (!stmt.isBlank()) st.execute(stmt);
            }
        }
    }

    private static String read(String classpath) throws IOException {
        try (var in = TestCatalogs.class.getResourceAsStream(classpath)) {
            if (in == null) throw new IOException("Missing " + classpath);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
