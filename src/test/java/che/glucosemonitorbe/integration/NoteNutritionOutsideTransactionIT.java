package che.glucosemonitorbe.integration;

import che.glucosemonitorbe.dto.*;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Review T1: saving a note through /api/notes looks its food up (USDA, Open Food Facts, LLM) with
 * no database transaction open, and the save then stores that profile.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings({"resource", "null"})
class NoteNutritionOutsideTransactionIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired private TestRestTemplate rest;
    @Autowired private UserRepository userRepository;
    @Autowired private NoteRepository noteRepository;
    @MockitoBean private FoodCompositionService foodCompositionService;

    /** Whether a transaction was open at each food lookup. */
    private final List<Boolean> txOpenAtLookup = new ArrayList<>();

    @BeforeEach
    void setUp() {
        userRepository.deleteAll();
        txOpenAtLookup.clear();
        when(foodCompositionService.composeFromText(any(), any(), any(), any())).thenAnswer(inv -> {
            txOpenAtLookup.add(TransactionSynchronizationManager.isActualTransactionActive());
            NutritionSnapshot s = new NutritionSnapshot();
            s.setTotalCarbs(inv.getArgument(3));
            s.setAbsorptionMode("SLOW_TEST");
            return s;
        });
    }

    private HttpHeaders login() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        RegisterRequest r = new RegisterRequest();
        r.setUsername("t1_" + suffix);
        r.setEmail("t1+" + suffix + "@example.com");
        r.setFullName("T1 User");
        r.setPassword("testpass123");
        rest.postForEntity("/api/auth/register", r, String.class);
        AuthRequest a = new AuthRequest();
        a.setUsername(r.getUsername());
        a.setPassword(r.getPassword());
        AuthResponse auth = rest.postForEntity("/api/auth/login", a, AuthResponse.class).getBody();
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(auth.getAccessToken());
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }

    @Test
    @DisplayName("create and edit look the food up with no transaction open and store the result")
    void lookupRunsOutsideTheTransaction() {
        HttpHeaders h = login();
        CreateNoteRequest create = new CreateNoteRequest();
        create.setTimestamp(LocalDateTime.now().withNano(0));
        create.setCarbs(40.0);
        create.setInsulin(0.0);
        create.setMeal("Lunch");
        create.setDetailedInput("rice 150g");

        ResponseEntity<NoteDto> created = rest.exchange("/api/notes", HttpMethod.POST, new HttpEntity<>(create, h), NoteDto.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID id = created.getBody().getId();
        Note stored = noteRepository.findById(id).orElseThrow();
        assertThat(stored.getAbsorptionMode()).isEqualTo("SLOW_TEST");
        assertThat(stored.getNutritionProfile()).contains("SLOW_TEST");

        // An edit of a note without a profile is looked up again, also outside the transaction.
        stored.setNutritionProfile(null);
        noteRepository.save(stored);
        UpdateNoteRequest update = new UpdateNoteRequest();
        update.setCarbs(50.0);
        ResponseEntity<NoteDto> updated = rest.exchange("/api/notes/" + id, HttpMethod.PUT, new HttpEntity<>(update, h), NoteDto.class);
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(noteRepository.findById(id).orElseThrow().getNutritionProfile()).contains("50.0");

        assertThat(txOpenAtLookup).containsExactly(false, false);
    }
}
