package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Persistence for {@link UserFoodResponse}. Delete methods need a surrounding transaction. */
@Repository
public interface UserFoodResponseRepository extends JpaRepository<UserFoodResponse, UserFoodResponse.Key> {

    List<UserFoodResponse> findByUserId(UUID userId);

    List<UserFoodResponse> findByUserIdAndStatusAndAbsorptionModel(UUID userId, FoodStatus status, String absorptionModel);

    void deleteByUserIdAndFoodIdNotIn(UUID userId, Collection<Long> foodIds);

    void deleteByUserId(UUID userId);
}
