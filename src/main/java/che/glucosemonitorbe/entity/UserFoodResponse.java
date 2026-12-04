package che.glucosemonitorbe.entity;

import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import jakarta.persistence.*;
import lombok.*;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Learned absorption speed/strength factors for one user and one catalog food.
 * See {@code V28__personal_food_response.sql}.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "user_food_response")
@IdClass(UserFoodResponse.Key.class)
public class UserFoodResponse {

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Id
    @Column(name = "food_id", nullable = false)
    private Long foodId;

    @Column(name = "absorption_model", nullable = false, length = 16)
    private String absorptionModel;

    @Column(name = "speed_scale", nullable = false)
    private Double speedScale;

    @Column(name = "strength_scale", nullable = false)
    private Double strengthScale;

    @Column(name = "clean_meals", nullable = false)
    private Integer cleanMeals;

    @Column(name = "mae_catalog")
    private Double maeCatalog;

    @Column(name = "mae_personal")
    private Double maePersonal;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private FoodStatus status;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Key implements Serializable {
        private UUID userId;
        private Long foodId;
    }
}
