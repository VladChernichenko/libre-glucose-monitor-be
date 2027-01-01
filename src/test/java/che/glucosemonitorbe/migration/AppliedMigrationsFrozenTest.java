package che.glucosemonitorbe.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Flyway keeps the checksum of every migration it has run, and a database refuses to start once an
 * applied file changes. So an applied migration is never edited: a schema change is a new file
 * (V3__..., V4__...). When a new migration has been applied to any database, add it here.
 */
class AppliedMigrationsFrozenTest {

    private static final Path DIR = Path.of("src/main/resources/db/migration");

    private static final Map<String, String> FROZEN = Map.of(
            "V1__baseline_schema.sql", "9355576e9ce75e62ea659bb94fd94f49554a076f82725249bb7c263d81bf36d0",
            "V2__reference_data.sql", "b9d4d129fbcec57a7082c8670f995cf29dc840c60fd4125bd4d44a5de36a9612");

    @Test
    void appliedMigrationsAreUnchanged() throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        FROZEN.forEach((file, expected) -> {
            try {
                String actual = HexFormat.of().formatHex(sha.digest(Files.readAllBytes(DIR.resolve(file))));
                assertThat(actual)
                        .as("%s is applied on existing databases: do not edit it, add a new V<n>__ migration", file)
                        .isEqualTo(expected);
            } catch (java.io.IOException e) {
                throw new AssertionError("Missing applied migration " + file, e);
            }
        });
    }
}
