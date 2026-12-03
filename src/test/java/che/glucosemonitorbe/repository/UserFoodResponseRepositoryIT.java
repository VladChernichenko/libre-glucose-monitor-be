package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.entity.MealFoodOutcome;
import che.glucosemonitorbe.entity.UserFoodResponse;
import che.glucosemonitorbe.hovorka.learning.food.FoodStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings({"resource", "null"})
class UserFoodResponseRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb").withUsername("test").withPassword("test");

    @Autowired private UserFoodResponseRepository repo;
    @Autowired private MealFoodOutcomeRepository outcomes;
    @Autowired private UserRepository userRepository;

    private UUID user;

    @BeforeEach
    void setUp() {
        outcomes.deleteAll();
        repo.deleteAll();
        User u = User.builder().username("foodresp").email("foodresp@example.com").password("hash")
                .fullName("Food Resp").role(User.Role.USER).enabled(true).accountNonExpired(true)
                .credentialsNonExpired(true).accountNonLocked(true).build();
        user = userRepository.save(u).getId();
    }

    private UserFoodResponse row(UUID u, long foodId, String model, FoodStatus status) {
        return UserFoodResponse.builder().userId(u).foodId(foodId).absorptionModel(model)
                .speedScale(1.0).strengthScale(1.0).cleanMeals(3).status(status)
                .updatedAt(LocalDateTime.now()).build();
    }

    @Test
    void savesAndFindsAppliedGammaRows() {
        repo.save(row(user, 7L, "GAMMA", FoodStatus.APPLIED));
        repo.save(row(user, 8L, "DALLA_MAN", FoodStatus.APPLIED));
        repo.save(row(user, 9L, "GAMMA", FoodStatus.LEARNING));
        assertThat(repo.findByUserIdAndStatusAndAbsorptionModel(user, FoodStatus.APPLIED, "GAMMA"))
                .extracting(UserFoodResponse::getFoodId).containsExactly(7L);
    }

    @Test
    void deleteByUserIdRemovesAllRows() {
        repo.save(row(user, 7L, "GAMMA", FoodStatus.APPLIED));
        repo.deleteByUserId(user);
        assertThat(repo.findByUserId(user)).isEmpty();
    }

    @Test
    void outcomeIsUniquePerNote() {
        UUID note = UUID.randomUUID();
        outcomes.saveAndFlush(outcome(note));
        assertThat(outcomes.existsByNoteId(note)).isTrue();
        assertThatThrownBy(() -> outcomes.saveAndFlush(outcome(note)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private MealFoodOutcome outcome(UUID note) {
        return MealFoodOutcome.builder().userId(user).noteId(note).mealAt(LocalDateTime.now())
                .personalCurveWait(false).peak0120(9.0).minutesTight(60).minutesInRange(50)
                .minutesUnder(10).cgmCoverage(0.9).recordedAt(LocalDateTime.now()).build();
    }
}
