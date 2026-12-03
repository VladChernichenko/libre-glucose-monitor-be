package che.glucosemonitorbe.repository;

import che.glucosemonitorbe.entity.MealFoodOutcome;
import che.glucosemonitorbe.entity.UserFoodResponse;
import org.junit.jupiter.api.Test;
import org.springframework.data.repository.query.parser.PartTree;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** DB-free guard: every derived query method name must parse against its entity (catches property typos). */
class FoodResponseRepositoryQueryNamesTest {

    @Test
    void derivedQueriesParseAgainstUserFoodResponse() {
        assertAllParse(UserFoodResponseRepository.class, UserFoodResponse.class);
    }

    @Test
    void derivedQueriesParseAgainstMealFoodOutcome() {
        assertAllParse(MealFoodOutcomeRepository.class, MealFoodOutcome.class);
    }

    private static void assertAllParse(Class<?> repo, Class<?> entity) {
        List<Method> derived = Arrays.stream(repo.getDeclaredMethods())
                .filter(m -> m.getName().matches("(find|exists|delete|count).*")).toList();
        assertThat(derived).isNotEmpty();
        for (Method m : derived) {
            new PartTree(m.getName(), entity);
        }
    }
}
