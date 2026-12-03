package che.glucosemonitorbe.entity;

import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.LocalDateTime;
import java.util.UUID;

/** What happened after one meal note, for reporting. See {@code V28__personal_food_response.sql}. */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "meal_food_outcome")
public class MealFoodOutcome {

    @Id
    @GeneratedValue
    @UuidGenerator
    @Column(name = "id")
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "note_id", nullable = false, unique = true)
    private UUID noteId;

    @Column(name = "meal_at", nullable = false)
    private LocalDateTime mealAt;

    @Column(name = "main_food_id")
    private Long mainFoodId;

    @Enumerated(EnumType.STRING)
    @Column(name = "food_status", length = 16)
    private FoodStatus foodStatus;

    @Column(name = "personal_curve_wait", nullable = false)
    private Boolean personalCurveWait;

    @Column(name = "suggested_wait_min")
    private Integer suggestedWaitMin;

    @Column(name = "observed_wait_min")
    private Integer observedWaitMin;

    @Column(name = "wait_followed")
    private Boolean waitFollowed;

    @Column(name = "peak_0_120", nullable = false)
    private Double peak0120;

    @Column(name = "minutes_tight", nullable = false)
    private Integer minutesTight;

    @Column(name = "minutes_in_range", nullable = false)
    private Integer minutesInRange;

    @Column(name = "minutes_under", nullable = false)
    private Integer minutesUnder;

    @Column(name = "cgm_coverage", nullable = false)
    private Double cgmCoverage;

    @Column(name = "recorded_at", nullable = false)
    private LocalDateTime recordedAt;
}
