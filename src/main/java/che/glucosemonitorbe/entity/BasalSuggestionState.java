package che.glucosemonitorbe.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/** When the user last accepted or dismissed the basal suggestion (UTC). The suggestion itself is not stored. */
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "basal_suggestion_state")
public class BasalSuggestionState {

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "last_action_at")
    private LocalDateTime lastActionAt;
}
