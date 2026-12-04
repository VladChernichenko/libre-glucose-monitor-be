package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.entity.MealFoodOutcome;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

/** Persistence for {@link MealFoodOutcome}. */
@Repository
public interface MealFoodOutcomeRepository extends JpaRepository<MealFoodOutcome, UUID> {

    boolean existsByNoteId(UUID noteId);
}
