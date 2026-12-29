package che.glucosemonitorbe.service.nutrition;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** {@code user_food}: names are stored lowercase and trimmed by the caller. */
@Repository
@RequiredArgsConstructor
public class UserFoodRepository {

    public record UserFood(String name, double carbs100g, double fiber100g, double protein100g,
                           double fat100g, double servingG) {}

    private final JdbcTemplate jdbc;

    public Optional<UserFood> find(UUID userId, String name) {
        return jdbc.query("""
                        SELECT name, carbs_100g, fiber_100g, protein_100g, fat_100g, serving_g
                        FROM user_food WHERE user_id = ? AND name = ?""",
                (rs, i) -> new UserFood(rs.getString(1), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4),
                        rs.getDouble(5), rs.getDouble(6)),
                userId, name).stream().findFirst();
    }

    public void save(UUID userId, UserFood f) {
        int updated = jdbc.update("""
                        UPDATE user_food SET carbs_100g = ?, fiber_100g = ?, protein_100g = ?, fat_100g = ?,
                               serving_g = ?, updated_at = now()
                        WHERE user_id = ? AND name = ?""",
                f.carbs100g(), f.fiber100g(), f.protein100g(), f.fat100g(), f.servingG(), userId, f.name());
        if (updated == 0) {
            jdbc.update("""
                            INSERT INTO user_food (user_id, name, carbs_100g, fiber_100g, protein_100g,
                                                   fat_100g, serving_g) VALUES (?, ?, ?, ?, ?, ?, ?)
                            ON CONFLICT DO NOTHING""",
                    userId, f.name(), f.carbs100g(), f.fiber100g(), f.protein100g(), f.fat100g(), f.servingG());
        }
    }
}
