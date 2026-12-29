package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.entity.BasalSuggestionState;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface BasalSuggestionStateRepository extends JpaRepository<BasalSuggestionState, UUID> {
}
