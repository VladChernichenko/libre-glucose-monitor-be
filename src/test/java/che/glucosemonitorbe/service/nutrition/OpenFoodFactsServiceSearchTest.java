package che.glucosemonitorbe.service.nutrition;

import che.glucosemonitorbe.entity.OFFProductDocument;
import che.glucosemonitorbe.repository.OFFProductRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.UncategorizedMongoDbException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenFoodFactsServiceSearchTest {

    private final RestTemplate rest = mock(RestTemplate.class);
    private final OFFProductRepository repo = mock(OFFProductRepository.class);
    private final OpenFoodFactsService service = new OpenFoodFactsService(rest, repo);

    private static OFFProductDocument product(String name) {
        OFFProductDocument d = new OFFProductDocument();
        d.setCode("123");
        d.setProductName(name);
        return d;
    }

    @Test
    void keywordsAreLowercaseWordsWithoutAccents() {
        assertThat(OpenFoodFactsService.keywords("Pâte à  Tartiner, Noisettes!"))
                .containsExactly("pate", "tartiner", "noisettes");
        assertThat(OpenFoodFactsService.keywords("a b")).isEmpty();
        assertThat(OpenFoodFactsService.keywords(null)).isEmpty();
    }

    @Test
    void aWordSearchUsesTheKeywordIndexAndSkipsTheSubstringScan() {
        when(repo.findByKeywords(eq(List.of("pizza")), any(Pageable.class))).thenReturn(List.of(product("Pizza")));

        assertThat(service.searchProducts("Pizza", 5)).hasSize(1);

        verify(repo, never()).findByProductNameContaining(anyString(), any(Pageable.class));
    }

    @Test
    void noKeywordHitFallsBackToTheSubstringScan() {
        when(repo.findByKeywords(any(), any(Pageable.class))).thenReturn(List.of());
        when(repo.findByProductNameContaining(eq("choc"), any(Pageable.class))).thenReturn(List.of(product("Chocolate")));

        assertThat(service.searchProducts("choc", 5)).hasSize(1);
    }

    @Test
    void aTimedOutLocalSearchFallsBackToTheRemoteApiInsteadOfFailing() {
        when(repo.findByKeywords(any(), any(Pageable.class)))
                .thenThrow(new UncategorizedMongoDbException("timed out", null));
        when(repo.findByProductNameContaining(any(), any(Pageable.class)))
                .thenThrow(new UncategorizedMongoDbException("timed out", null));
        when(rest.exchange(any(String.class), any(), any(), any(Class.class)))
                .thenThrow(new RestClientException("offline"));

        assertThat(service.searchProducts("glucometer", 5)).isEmpty();

        verify(rest).exchange(any(String.class), any(), any(), any(Class.class));
    }
}
