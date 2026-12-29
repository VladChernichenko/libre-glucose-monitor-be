package che.glucosemonitorbe.assistant.snapshot;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ForecastSnapshotRepository extends JpaRepository<ForecastSnapshot, UUID> {

    Optional<ForecastSnapshot> findByNoteId(UUID noteId);

    List<ForecastSnapshot> findByNoteIdInAndExcludedFalse(java.util.Collection<UUID> noteIds);

    List<ForecastSnapshot> findByCompleteFalseAndExcludedFalse();

    List<ForecastSnapshot> findByUserIdAndExcludedFalseAndMadeAtGreaterThanEqual(UUID userId, Instant since);

    /**
     * The user's scored meals, newest first: live snapshots of a note with carbs (rescue carbs are not a
     * meal) whose +60 and +120 checks are both in.
     */
    @Query("SELECT s FROM ForecastSnapshot s, Note n WHERE n.id = s.noteId AND s.userId = :userId "
            + "AND s.excluded = false AND s.check60Hit IS NOT NULL AND s.check120Hit IS NOT NULL "
            + "AND n.carbs > 0 AND n.type <> 'hypo_treatment' ORDER BY s.madeAt DESC")
    List<ForecastSnapshot> findScoredMeals(@Param("userId") UUID userId, Pageable page);

    @Modifying
    @Transactional
    @Query("DELETE FROM ForecastSnapshot s WHERE s.noteId = :noteId")
    int deleteByNoteId(@Param("noteId") UUID noteId);
}
