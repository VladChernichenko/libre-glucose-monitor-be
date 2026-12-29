package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.entity.UserDigitalTwin;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

/** Persistence access for the per-user {@link UserDigitalTwin} (at most one row per user). */
@Repository
public interface UserDigitalTwinRepository extends JpaRepository<UserDigitalTwin, UUID> {

    Optional<UserDigitalTwin> findByUserId(UUID userId);

    /** ISF and carb scales back to 1; the other fitted values stay. */
    @Modifying(flushAutomatically = true)
    @Query("update UserDigitalTwin t set t.isfScale = 1.0, t.agScale = 1.0 where t.userId = :userId")
    int neutraliseDoseScales(@Param("userId") UUID userId);
}
