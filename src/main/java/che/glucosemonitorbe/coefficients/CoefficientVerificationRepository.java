package che.glucosemonitorbe.coefficients;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CoefficientVerificationRepository extends JpaRepository<CoefficientVerification, UUID> {

    Optional<CoefficientVerification> findFirstByUserIdAndStatusIn(UUID userId, Collection<Status> statuses);

    Optional<CoefficientVerification> findFirstByUserIdOrderByAcceptedAtDesc(UUID userId);

    List<CoefficientVerification> findByStatus(Status status);

    List<CoefficientVerification> findByUserIdAndStatus(UUID userId, Status status);

    /**
     * Closes a record with the user's decision, only if it still awaits one.
     *
     * @return 1 if closed, 0 if it is no longer AWAITING_DECISION
     */
    @Transactional
    @Modifying
    @Query("UPDATE CoefficientVerification v SET v.status = :status, v.closedAt = :closedAt "
            + "WHERE v.id = :id AND v.status = che.glucosemonitorbe.coefficients.Status.AWAITING_DECISION")
    int closeIfAwaiting(@Param("id") UUID id, @Param("status") Status status,
                        @Param("closedAt") LocalDateTime closedAt);

    /**
     * Writes what the evaluator found, unless the record has left RUNNING meanwhile: a manual change of
     * coefficients cancels it, and that must not be overwritten.
     *
     * @return 1 if written, 0 if the record is no longer RUNNING
     */
    @Transactional
    @Modifying
    @Query("UPDATE CoefficientVerification v SET v.status = :#{#r.status}, v.verdict = :#{#r.verdict}, "
            + "v.verifiedUntil = :#{#r.verifiedUntil}, v.closedAt = :#{#r.closedAt}, "
            + "v.hypoTriggered = :#{#r.hypoTriggered}, v.comparedPairs = :#{#r.comparedPairs}, "
            + "v.hypoBefore = :#{#r.hypoBefore}, v.hypoAfter = :#{#r.hypoAfter}, "
            + "v.errorOldMmol = :#{#r.errorOldMmol}, v.errorNewMmol = :#{#r.errorNewMmol} "
            + "WHERE v.id = :#{#r.id} AND v.status = che.glucosemonitorbe.coefficients.Status.RUNNING")
    int updateIfRunning(@Param("r") CoefficientVerification result);

    /**
     * Cancels a record only while it is still open, so a manual change never overwrites a decision made
     * meanwhile.
     *
     * @return 1 if cancelled, 0 if it is already closed
     */
    @Transactional
    @Modifying
    @Query("UPDATE CoefficientVerification v SET v.status = che.glucosemonitorbe.coefficients.Status.CANCELLED, "
            + "v.closedAt = :closedAt WHERE v.id = :id AND v.status IN ("
            + "che.glucosemonitorbe.coefficients.Status.RUNNING, "
            + "che.glucosemonitorbe.coefficients.Status.AWAITING_DECISION)")
    int cancelIfOpen(@Param("id") UUID id, @Param("closedAt") LocalDateTime closedAt);
}
