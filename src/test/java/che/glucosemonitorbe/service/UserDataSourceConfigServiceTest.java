package che.glucosemonitorbe.service;

import che.glucosemonitorbe.domain.User;
import che.glucosemonitorbe.domain.UserDataSourceConfig;
import che.glucosemonitorbe.dto.DataSourceConfigRequestDto;
import che.glucosemonitorbe.dto.UserDataSourceConfigDto;
import che.glucosemonitorbe.repository.UserDataSourceConfigRepository;
import che.glucosemonitorbe.service.libre.LibreLinkUpSessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@SuppressWarnings("null")
class UserDataSourceConfigServiceTest {

    /**
     * Nightscout URLs pass through {@link che.glucosemonitorbe.nightscout.NightscoutUrlValidator},
     * the SSRF guard, which resolves the host and rejects private/loopback/link-local targets. A
     * literal IP is parsed numerically by the JVM, so the guard runs its full path with no DNS
     * lookup and this test behaves the same online, in CI, and offline. 198.18.0.7 is in the RFC
     * 2544 benchmarking range: outside every blocked range, and non-routable on the public
     * internet. See NightscoutUrlValidatorTest for the guard's own contract, including that this
     * literal is accepted.
     *
     * <p>The previous value, {@code ns.example.com}, is a subdomain that does not exist, so it
     * failed to resolve in every environment.
     */
    private static final String NIGHTSCOUT_URL = "https://198.18.0.7";

    @Mock
    private UserDataSourceConfigRepository repository;

    @Mock
    private UserService userService;

    @Mock
    private LibreLinkUpSessionStore libreSessionStore;

    @InjectMocks
    private UserDataSourceConfigService service;

    @Test
    void libreConfigChanges_dropPersistedLibreSession() {
        UUID userId = UUID.randomUUID();
        UUID configId = UUID.randomUUID();
        UserDataSourceConfig config = new UserDataSourceConfig(user(userId), "libre@example.com", "pw", "patient", true);
        config.setId(configId);
        when(repository.findById(configId)).thenReturn(Optional.of(config));
        when(repository.save(config)).thenReturn(config);

        service.activateConfig(userId, configId);
        service.deactivateConfig(userId, configId);
        service.deleteConfig(userId, configId);

        verify(libreSessionStore, times(3)).clear(userId);
    }

    @Test
    void nightscoutConfigChanges_keepLibreSession() {
        UUID userId = UUID.randomUUID();
        UUID configId = UUID.randomUUID();
        UserDataSourceConfig config = new UserDataSourceConfig(user(userId), NIGHTSCOUT_URL, "sec", "tok");
        config.setId(configId);
        when(repository.findById(configId)).thenReturn(Optional.of(config));

        service.deactivateConfig(userId, configId);
        service.deleteConfig(userId, configId);

        verifyNoInteractions(libreSessionStore);
    }

    @Test
    void saveConfigCreatesNightscoutConfig() {
        UUID userId = UUID.randomUUID();
        User user = user(userId);
        when(userService.getUserById(userId)).thenReturn(user);
        doNothing().when(repository).deactivateConfigsByUserIdAndDataSource(userId, UserDataSourceConfig.DataSourceType.NIGHTSCOUT);

        DataSourceConfigRequestDto request = DataSourceConfigRequestDto.builder()
                .dataSource(UserDataSourceConfig.DataSourceType.NIGHTSCOUT)
                .nightscoutUrl(NIGHTSCOUT_URL)
                .nightscoutApiSecret("sec")
                .nightscoutApiToken("tok")
                .isActive(true)
                .build();

        UserDataSourceConfig saved = new UserDataSourceConfig(user, NIGHTSCOUT_URL, "sec", "tok");
        saved.setId(UUID.randomUUID());
        when(repository.save(any(UserDataSourceConfig.class))).thenReturn(saved);

        UserDataSourceConfigDto result = service.saveConfig(userId, request);

        assertNotNull(result);
        assertEquals(UserDataSourceConfig.DataSourceType.NIGHTSCOUT, result.getDataSource());
        assertEquals(NIGHTSCOUT_URL, result.getNightscoutUrl());
    }

    @Test
    void getAllConfigsReturnsMappedDtos() {
        UUID userId = UUID.randomUUID();
        User user = user(userId);
        UserDataSourceConfig config = new UserDataSourceConfig(user, NIGHTSCOUT_URL, "sec", "tok");
        config.setId(UUID.randomUUID());
        when(repository.findByUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of(config));

        List<UserDataSourceConfigDto> result = service.getAllConfigs(userId);

        assertEquals(1, result.size());
        assertEquals(config.getId(), result.get(0).getId());
        assertEquals(userId, result.get(0).getUserId());
    }

    @Test
    void activateConfigFailsForDifferentUser() {
        UUID userId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID configId = UUID.randomUUID();

        UserDataSourceConfig config = new UserDataSourceConfig();
        config.setId(configId);
        config.setDataSource(UserDataSourceConfig.DataSourceType.NIGHTSCOUT);
        config.setUser(user(otherUserId));
        when(repository.findById(configId)).thenReturn(Optional.of(config));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.activateConfig(userId, configId));
        assertTrue(ex.getMessage().contains("does not belong"));
    }

    @Test
    void deactivateAndDeleteConfigCallsRepository() {
        UUID userId = UUID.randomUUID();
        UUID configId = UUID.randomUUID();
        UserDataSourceConfig config = new UserDataSourceConfig(user(userId), NIGHTSCOUT_URL, "sec", "tok");
        config.setId(configId);
        when(repository.findById(configId)).thenReturn(Optional.of(config));

        service.deactivateConfig(userId, configId);
        service.deleteConfig(userId, configId);

        verify(repository).save(config);
        verify(repository).delete(config);
    }

    @Test
    void testConfigNightscoutReturnsFalseWhenUrlBlank() {
        UUID userId = UUID.randomUUID();
        UUID configId = UUID.randomUUID();
        UserDataSourceConfig config = new UserDataSourceConfig();
        config.setId(configId);
        config.setUser(user(userId));
        config.setDataSource(UserDataSourceConfig.DataSourceType.NIGHTSCOUT);
        config.setNightscoutUrl("   ");
        when(repository.findById(configId)).thenReturn(Optional.of(config));

        boolean result = service.testConfig(userId, configId);
        assertFalse(result);
    }

    // -- Re-saving the form must not wipe credentials the GET never returns ------

    private UserDataSourceConfig resaveWithBlankCredentials(String storedUrl, String requestUrl) {
        UUID userId = UUID.randomUUID();
        User user = user(userId);
        when(userService.getUserById(userId)).thenReturn(user);
        UserDataSourceConfig previous = new UserDataSourceConfig(user, storedUrl, "stored-secret", "stored-token");
        when(repository.findByUserIdAndDataSourceAndIsActiveTrue(userId, UserDataSourceConfig.DataSourceType.NIGHTSCOUT))
                .thenReturn(Optional.of(previous));
        when(repository.save(any(UserDataSourceConfig.class))).thenAnswer(inv -> inv.getArgument(0));

        service.saveConfig(userId, DataSourceConfigRequestDto.builder()
                .dataSource(UserDataSourceConfig.DataSourceType.NIGHTSCOUT)
                .nightscoutUrl(requestUrl)
                .isActive(true)
                .build());

        org.mockito.ArgumentCaptor<UserDataSourceConfig> saved = org.mockito.ArgumentCaptor.forClass(UserDataSourceConfig.class);
        verify(repository).save(saved.capture());
        return saved.getValue();
    }

    @Test
    void saveConfig_sameUrlWithBlankCredentials_keepsStoredSecretAndToken() {
        UserDataSourceConfig saved = resaveWithBlankCredentials(NIGHTSCOUT_URL, NIGHTSCOUT_URL + "/");

        assertEquals("stored-secret", saved.getNightscoutApiSecret());
        assertEquals("stored-token", saved.getNightscoutApiToken());
    }

    @Test
    void saveConfig_newUrlWithBlankCredentials_doesNotCarryOldCredentials() {
        UserDataSourceConfig saved = resaveWithBlankCredentials("https://198.18.0.8", NIGHTSCOUT_URL);

        assertNull(saved.getNightscoutApiSecret());
        assertNull(saved.getNightscoutApiToken());
    }

    @Test
    void saveConfig_newSecretTyped_replacesStoredCredentials() {
        UUID userId = UUID.randomUUID();
        User user = user(userId);
        when(userService.getUserById(userId)).thenReturn(user);
        when(repository.findByUserIdAndDataSourceAndIsActiveTrue(userId, UserDataSourceConfig.DataSourceType.NIGHTSCOUT))
                .thenReturn(Optional.of(new UserDataSourceConfig(user, NIGHTSCOUT_URL, "old", "old-token")));
        when(repository.save(any(UserDataSourceConfig.class))).thenAnswer(inv -> inv.getArgument(0));

        service.saveConfig(userId, DataSourceConfigRequestDto.builder()
                .dataSource(UserDataSourceConfig.DataSourceType.NIGHTSCOUT)
                .nightscoutUrl(NIGHTSCOUT_URL)
                .nightscoutApiSecret("new")
                .isActive(true)
                .build());

        org.mockito.ArgumentCaptor<UserDataSourceConfig> saved = org.mockito.ArgumentCaptor.forClass(UserDataSourceConfig.class);
        verify(repository).save(saved.capture());
        assertEquals("new", saved.getValue().getNightscoutApiSecret());
        assertNull(saved.getValue().getNightscoutApiToken());
    }

    // -- A4: convertToDto must not expose plaintext credentials ---------------

    /**
     * BUG: A4 - UserDataSourceConfigService.convertToDto maps nightscoutApiSecret
     * and librePassword directly from the entity to the DTO in plaintext.
     * These fields are sensitive and must be masked or omitted from API responses.
     *
     * This test:
     *   1. Saves a Nightscout config with a plaintext secret "super-secret"
     *   2. Inspects the returned DTO
     *   3. Asserts nightscoutApiSecret is null or masked (not "super-secret")
     *
     * This test FAILS because the current implementation exposes the raw secret.
     */
    @Test
    void a4_saveConfig_returnedDto_mustNotContainPlaintextNightscoutApiSecret() {
        UUID userId = UUID.randomUUID();
        User user = user(userId);
        when(userService.getUserById(userId)).thenReturn(user);
        doNothing().when(repository).deactivateConfigsByUserIdAndDataSource(userId, UserDataSourceConfig.DataSourceType.NIGHTSCOUT);

        DataSourceConfigRequestDto request = DataSourceConfigRequestDto.builder()
                .dataSource(UserDataSourceConfig.DataSourceType.NIGHTSCOUT)
                .nightscoutUrl(NIGHTSCOUT_URL)
                .nightscoutApiSecret("super-secret")
                .nightscoutApiToken("tok")
                .isActive(true)
                .build();

        UserDataSourceConfig saved = new UserDataSourceConfig(user, NIGHTSCOUT_URL, "super-secret", "tok");
        saved.setId(UUID.randomUUID());
        when(repository.save(any(UserDataSourceConfig.class))).thenReturn(saved);

        UserDataSourceConfigDto result = service.saveConfig(userId, request);

        // BUG: result.getNightscoutApiSecret() returns "super-secret" - FAILS
        assertNull(result.getNightscoutApiSecret(),
                "nightscoutApiSecret must be null or masked in DTO response; found: " + result.getNightscoutApiSecret());
    }

    /**
     * BUG: A4 companion - getAllConfigs must also mask librePassword in DTOs.
     */
    @Test
    void a4_getAllConfigs_returnedDto_mustNotContainPlaintextLibrePassword() {
        UUID userId = UUID.randomUUID();
        User user = user(userId);

        // Create a LibreLinkUp config with a password
        UserDataSourceConfig config = new UserDataSourceConfig(user, "libre@example.com", "secret-pw", "patient-001", true);
        config.setId(UUID.randomUUID());
        when(repository.findByUserIdOrderByCreatedAtDesc(userId)).thenReturn(java.util.List.of(config));

        java.util.List<UserDataSourceConfigDto> results = service.getAllConfigs(userId);
        assertEquals(1, results.size());

        // BUG: librePassword is exposed as plaintext - FAILS
        assertNull(results.get(0).getLibrePassword(),
                "librePassword must be null or masked in DTO response; found: " + results.get(0).getLibrePassword());
    }

    private static User user(UUID id) {
        User user = new User();
        user.setId(id);
        user.setUsername("u");
        user.setEmail("u@example.com");
        user.setPassword("p");
        user.setRole(User.Role.USER);
        return user;
    }
}
