package che.glucosemonitorbe.coefficients;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CoefficientVerificationRepository extends JpaRepository<CoefficientVerification, UUID> {

    Optional<CoefficientVerification> findFirstByUserIdAndStatusIn(UUID userId, Collection<Status> statuses);

    Optional<CoefficientVerification> findFirstByUserIdOrderByAcceptedAtDesc(UUID userId);

    List<CoefficientVerification> findByStatus(Status status);
}
