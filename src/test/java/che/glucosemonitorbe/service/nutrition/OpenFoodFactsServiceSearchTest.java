package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.repository.OFFProductRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenFoodFactsServiceSearchTest {

    @Test
    void aTimedOutLocalSearchFallsBackToTheRemoteApiInsteadOfFailing() {
        RestTemplate rest = mock(RestTemplate.class);
        OFFProductRepository repo = mock(OFFProductRepository.class);
        when(repo.findByProductNameContaining(any(), any(Pageable.class)))
                .thenThrow(new org.springframework.data.mongodb.UncategorizedMongoDbException("timed out", null));
        when(rest.exchange(any(String.class), any(), any(), any(Class.class)))
                .thenThrow(new RestClientException("offline"));
        OpenFoodFactsService service = new OpenFoodFactsService(rest, repo);

        assertThat(service.searchProducts("glucometer", 5)).isEmpty();

        verify(rest).exchange(any(String.class), any(), any(), any(Class.class));
    }
}
