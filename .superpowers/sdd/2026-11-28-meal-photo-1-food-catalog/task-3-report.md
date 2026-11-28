# Task 3 report

## Implemented
- `FoodCatalogRepository` (JdbcTemplate): `loadAll` (food x alias x nutrient LEFT JOIN food_gi; alias lowercased+trimmed; displayName = alias equal to canonical_name else alphabetically first alias; typicalServingG from food), `insertFood` (ON CONFLICT DO NOTHING, returns existing id, also adds the display alias), `insertNutrient`, `insertGi`, `addAlias` (all ON CONFLICT DO NOTHING). `NutrientValues` record.
- `FoodCatalog(FoodCatalogRepository)`: `volatile` index, built at construction and in `reload()`. Public `FoodCatalog(FoodCatalogIndex)` for tests (public, not package-private, because `TestCatalogs` lives in the `catalog` package per the brief); `reload()` throws on it.
- SQLite removed from main: `sqlite-jdbc` is now `testImplementation`; seed `schema.sql`/`seed.sql` moved (git mv) to `src/test/resources/food/`; `scripts/convert_food_seed.py` path updated. No `app.food-catalog.path` existed in any yml (only in the Java @Value), nothing else to drop.
- `TestCatalogs.fromLegacySeed()`; `FoodCatalogTest` and `FoodCompositionServiceTest` switched to it (TempDir removed).

## Deviation
- `GlucoseMonitorBeApplicationTests` runs with `spring.flyway.enabled=false` on H2 (no catalog tables), contrary to the brief's note, so the catalog cannot load there. I added `@MockitoBean FoodCatalogRepository` (empty `loadAll`) to that test.
- `FoodCatalogRepositoryIT.loadAll` assertion filters `foodId < 1000` (seed rows) since other tests in the class insert foods into the shared container.
- Gradle needs JDK 21 (`JAVA_HOME=$(/usr/libexec/java_home -v 21)`); default JDK 25 breaks the build script.

## Tests
RED: first run of the IT failed at compile (no repository/NutrientValues). GREEN:
`./gradlew test --tests '*FoodCatalogRepositoryIT' --tests '*FoodCatalogTest' --tests '*FoodCatalogIndexTest' --tests '*FoodCompositionServiceTest' --tests '*GlucoseMonitorBeApplicationTests'` -> BUILD SUCCESSFUL.
(Intermediate failures: contextLoads on missing H2 tables, IT count 189 vs 187; both fixed as above.)

## Fix report (review round)
- Repository: all four inserts now `ON CONFLICT DO NOTHING` (no conflict target; H2-valid). `insertFood` still returns the existing id (insert, then select by name).
- `insertGi` throws IllegalArgumentException on null/blank `sourceRef`. Because the class is a `@Repository`, Spring wraps it in InvalidDataAccessApiUsageException, so the IT asserts `hasRootCauseInstanceOf(IllegalArgumentException)`.
- IT: calling `insertGi` twice with identical args leaves one `food_gi` row; blank sourceRef rejected.
- `ExistingDbUpgradeIT`: max Flyway version 24 -> 27 (both asserts), DisplayName "Flyway V27".
- Command: `JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew test --tests '*FoodCatalogRepositoryIT' --tests '*ExistingDbUpgradeIT'` -> BUILD SUCCESSFUL.
