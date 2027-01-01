package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.exception.GlobalExceptionHandler;
import che.glucosemonitorbe.exception.InvalidConfigurationException;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.service.UserSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Failures reach GlobalExceptionHandler instead of turning into an empty 400 (review E1). */
@ExtendWith(MockitoExtension.class)
class UserSettingsControllerErrorsTest {

    @Mock private UserSettingsService userSettingsService;
    @Mock private UserService userService;

    private final UUID userId = UUID.randomUUID();
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken("alice", null);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        when(userService.getUserByUsername("alice"))
                .thenReturn(UserDto.builder().id(userId).username("alice").build());
        mockMvc = MockMvcBuilders.standaloneSetup(new UserSettingsController(userSettingsService, userService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("a database failure while reading settings is a 503 with an error body, not an empty 400")
    void databaseFailureIs503() throws Exception {
        when(userSettingsService.getUserSettings(userId))
                .thenThrow(new DataAccessResourceFailureException("connection refused"));

        mockMvc.perform(get("/api/user-settings").principal(auth))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503));
    }

    @Test
    @DisplayName("a rejected setting is a 400 that says why")
    void invalidConfigurationIs400WithMessage() throws Exception {
        when(userSettingsService.saveUserSettings(eq(userId), any(UserSettingsDTO.class)))
                .thenThrow(new InvalidConfigurationException("Prediction engine EMPIRICAL is not available"));

        mockMvc.perform(put("/api/user-settings").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Prediction engine EMPIRICAL is not available"));
    }

    @Test
    @DisplayName("settings still come back as before")
    void readReturnsSettings() throws Exception {
        when(userSettingsService.getUserSettings(userId))
                .thenReturn(new UserSettingsDTO());

        mockMvc.perform(get("/api/user-settings").principal(auth))
                .andExpect(status().isOk());
    }
}
