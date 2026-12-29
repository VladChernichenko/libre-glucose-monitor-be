package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.entity.UserSettings;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.repository.UserRepository;
import che.glucosemonitorbe.repository.UserSettingsRepository;
import che.glucosemonitorbe.service.UserSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The reset against a real database: its SQL, the user-row lock and the rollback. */
@SpringBootTest(properties = {
        "app.features.digital-twin-enabled=true",
        "app.features.coefficient-verification-enabled=true",
        "app.features.twin-proposals-enabled=true"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@SuppressWarnings("resource")
class TwinScaleResetIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(che.glucosemonitorbe.TestPostgres.IMAGE)
                    .withDatabaseName("testdb")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired private TwinScaleReset reset;
    @Autowired private UserSettingsService userSettingsService;
    @Autowired private UserSettingsRepository settingsRepository;
    @Autowired private UserDigitalTwinRepository twinRepository;
    @Autowired private TwinWindowScaleRepository windowRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    private UUID userId;

    @BeforeEach
    void setUp() {
        windowRepository.deleteAll();
        twinRepository.deleteAll();
        settingsRepository.deleteAll();
        userRepository.deleteAll();
        userId = userRepository.save(User.builder()
                .username("twin").email("twin@example.com").password("hash").fullName("twin")
                .role(User.Role.USER).enabled(true).accountNonExpired(true)
                .credentialsNonExpired(true).accountNonLocked(true)
                .build()).getId();
        settingsRepository.save(new UserSettings(userId));
        twinRepository.save(UserDigitalTwin.builder().userId(userId).isfScale(1.2).agScale(1.1).applied(true).build());
        windowRepository.save(TwinWindowScale.builder().userId(userId).mealWindow(MealWindow.LUNCH)
                .isfScale(1.3).isfEvents(3).fittedAt(LocalDateTime.of(2026, 12, 28, 3, 0)).build());
    }

    private UserSettingsDTO lunchIsf(double isf) {
        UserSettingsDTO request = new UserSettingsDTO();
        request.setIsfLunch(isf);
        return request;
    }

    private void assertScales(double isf, double ag, int windowRows) {
        UserDigitalTwin twin = twinRepository.findByUserId(userId).orElseThrow();
        assertThat(twin.getIsfScale()).isEqualTo(isf);
        assertThat(twin.getAgScale()).isEqualTo(ag);
        assertThat(windowRepository.findByUserId(userId)).hasSize(windowRows);
    }

    @Test
    void aSavedCoefficientNeutralisesTheStoredScales() {
        userSettingsService.saveUserSettings(userId, lunchIsf(2.4));

        assertScales(1.0, 1.0, 0);
    }

    @Test
    void rollbackLeavesScales() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            userSettingsService.saveUserSettings(userId, lunchIsf(2.4));
            status.setRollbackOnly();
        });

        assertScales(1.2, 1.1, 1);
    }

    @Test
    void aFitWaitsForAnUncommittedChangeAndIsThenRefused() throws Exception {
        UserSettingsDTO fittedOn = userSettingsService.getUserSettings(userId);
        CountDownLatch changed = new CountDownLatch(1);
        CountDownLatch mayCommit = new CountDownLatch(1);
        AtomicBoolean written = new AtomicBoolean();
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> change = threads.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        userSettingsService.saveUserSettings(userId, lunchIsf(2.4));
                        changed.countDown();
                        await(mayCommit);
                    }));
            assertThat(changed.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Boolean> fit = threads.submit(() -> reset.writeIfCurrent(userId, fittedOn, () -> written.set(true)));

            assertThatThrownBy(() -> fit.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
            mayCommit.countDown();

            change.get(10, TimeUnit.SECONDS);
            assertThat(fit.get(10, TimeUnit.SECONDS)).isFalse();
            assertThat(written).isFalse();
        } finally {
            mayCommit.countDown();
            threads.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aFitStartedBeforeTheChangeCannotWrite() {
        UserSettingsDTO fittedOn = userSettingsService.getUserSettings(userId);
        userSettingsService.saveUserSettings(userId, lunchIsf(2.4));
        AtomicBoolean written = new AtomicBoolean();

        assertThat(reset.writeIfCurrent(userId, fittedOn, () -> written.set(true))).isFalse();
        assertThat(written).isFalse();
        assertThat(reset.writeIfCurrent(userId, userSettingsService.getUserSettings(userId),
                () -> twinRepository.findByUserId(userId).ifPresent(t -> {
                    t.setIsfScale(1.1);
                    twinRepository.save(t);
                }))).isTrue();
        assertThat(twinRepository.findByUserId(userId).orElseThrow().getIsfScale()).isEqualTo(1.1);
    }
}
