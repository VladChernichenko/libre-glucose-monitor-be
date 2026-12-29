package che.glucosemonitorbe.entity;

import che.glucosemonitorbe.domain.MealWindow;
import jakarta.persistence.*;
import lombok.*;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One meal window's scales from the last nightly twin fit. A null scale means the window has none of
 * its own (too few events, or a fit that did not converge) and the day-wide one holds.
 */
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "twin_window_scales")
@IdClass(TwinWindowScale.Key.class)
public class TwinWindowScale {

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Id
    @Enumerated(EnumType.STRING)
    @Column(name = "meal_window", nullable = false, length = 16)
    private MealWindow mealWindow;

    @Column(name = "isf_scale")
    private Double isfScale;

    @Column(name = "ag_scale")
    private Double agScale;

    @Column(name = "isf_events", nullable = false)
    private int isfEvents;

    @Column(name = "ag_events", nullable = false)
    private int agEvents;

    @Column(name = "fitted_at", nullable = false)
    private LocalDateTime fittedAt;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Key implements Serializable {
        private UUID userId;
        private MealWindow mealWindow;
    }
}
