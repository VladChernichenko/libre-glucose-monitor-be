package che.glucosemonitorbe.coefficients;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One accepted change of coefficients and its verification by forecast.
 * See {@code V29__coefficient_verifications.sql}.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "coefficient_verifications")
public class CoefficientVerification {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "accepted_at", nullable = false)
    private LocalDateTime acceptedAt;

    @Column(name = "verified_until")
    private LocalDateTime verifiedUntil;

    @Column(name = "closed_at")
    private LocalDateTime closedAt;

    @Embedded
    @AttributeOverride(name = "isfBreakfast", column = @Column(name = "previous_isf_breakfast"))
    @AttributeOverride(name = "isfLunch", column = @Column(name = "previous_isf_lunch"))
    @AttributeOverride(name = "isfDinner", column = @Column(name = "previous_isf_dinner"))
    @AttributeOverride(name = "isfNight", column = @Column(name = "previous_isf_night"))
    @AttributeOverride(name = "csfBreakfast", column = @Column(name = "previous_csf_breakfast"))
    @AttributeOverride(name = "csfLunch", column = @Column(name = "previous_csf_lunch"))
    @AttributeOverride(name = "csfDinner", column = @Column(name = "previous_csf_dinner"))
    @AttributeOverride(name = "csfNight", column = @Column(name = "previous_csf_night"))
    private CoefficientSet previous;

    @Embedded
    @AttributeOverride(name = "isfBreakfast", column = @Column(name = "applied_isf_breakfast"))
    @AttributeOverride(name = "isfLunch", column = @Column(name = "applied_isf_lunch"))
    @AttributeOverride(name = "isfDinner", column = @Column(name = "applied_isf_dinner"))
    @AttributeOverride(name = "isfNight", column = @Column(name = "applied_isf_night"))
    @AttributeOverride(name = "csfBreakfast", column = @Column(name = "applied_csf_breakfast"))
    @AttributeOverride(name = "csfLunch", column = @Column(name = "applied_csf_lunch"))
    @AttributeOverride(name = "csfDinner", column = @Column(name = "applied_csf_dinner"))
    @AttributeOverride(name = "csfNight", column = @Column(name = "applied_csf_night"))
    private CoefficientSet applied;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private Status status;

    @Enumerated(EnumType.STRING)
    @Column(name = "verdict", length = 20)
    private Verdict verdict;

    @Column(name = "hypo_triggered", nullable = false)
    private boolean hypoTriggered;

    @Column(name = "compared_pairs")
    private Integer comparedPairs;

    @Column(name = "hypo_before")
    private Integer hypoBefore;

    @Column(name = "hypo_after")
    private Integer hypoAfter;

    @Column(name = "error_old_mmol")
    private Double errorOldMmol;

    @Column(name = "error_new_mmol")
    private Double errorNewMmol;

    /** Hibernate loads an embeddable whose columns are all NULL as null; callers get the empty set instead. */
    public CoefficientSet getPrevious() {
        return previous == null ? CoefficientSet.EMPTY : previous;
    }

    public CoefficientSet getApplied() {
        return applied == null ? CoefficientSet.EMPTY : applied;
    }
}
