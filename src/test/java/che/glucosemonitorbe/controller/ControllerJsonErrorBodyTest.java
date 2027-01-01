package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.exception.GlobalExceptionHandler;
import che.glucosemonitorbe.nightscout.NightScoutIntegration;
import che.glucosemonitorbe.service.InsulinCatalogService;
import che.glucosemonitorbe.service.UserDataSourceConfigService;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Error paths of the insulin catalog, insulin preferences and data source config controllers answer
 * with the standard JSON error body (GlobalExceptionHandler), so the app can show the reason.
 */
@ExtendWith(MockitoExtension.class)
class ControllerJsonErrorBodyTest {

    @Mock InsulinCatalogService insulinCatalogService;
    @Mock UserInsulinPreferencesService userInsulinPreferencesService;
    @Mock UserDataSourceConfigService configService;
    @Mock NightScoutIntegration nightScoutIntegration;
    @Mock UserService userService;

    private final UUID userId = UUID.randomUUID();
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken("alice", null);

    private MockMvc mvc(Object controller) {
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private void knownUser() {
        when(userService.getUserByUsername("alice")).thenReturn(UserDto.builder().id(userId).username("alice").build());
    }

    @Test
    void unknownInsulinCategoryIs400WithTheReason() throws Exception {
        mvc(new InsulinCatalogController(insulinCatalogService))
                .perform(get("/api/insulin-catalog").param("category", "ULTRA"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value(containsString("Unknown insulin category 'ULTRA'")))
                .andExpect(jsonPath("$.path").value("/api/insulin-catalog"));
    }

    @Test
    void rejectedInsulinPreferencesAre400WithTheReason() throws Exception {
        knownUser();
        when(userInsulinPreferencesService.savePreferences(eq(userId), any()))
                .thenThrow(new IllegalArgumentException("Rapid insulin must be a RAPID category type: TRESIBA"));

        mvc(new UserInsulinPreferencesController(userInsulinPreferencesService, userService))
                .perform(put("/api/user/insulin-preferences").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rapidInsulinCode\":\"TRESIBA\",\"longActingInsulinCode\":\"TRESIBA\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.message").value("Rapid insulin must be a RAPID category type: TRESIBA"));
    }

    private UserDataSourceConfigController dataSourceController() {
        return new UserDataSourceConfigController(configService, userService, nightScoutIntegration);
    }

    @Test
    void invalidDataSourceConfigIs400WithTheReason() throws Exception {
        knownUser();
        when(configService.saveConfig(eq(userId), any()))
                .thenThrow(new IllegalArgumentException("Invalid data source type: LIBRE_LINK_UP"));

        mvc(dataSourceController())
                .perform(post("/api/user/data-source-config").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dataSource\":\"NIGHTSCOUT\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.message").value("Invalid data source type: LIBRE_LINK_UP"));
    }

    @Test
    void unexpectedDataSourceConfigFailureIs500WithoutTheInternalText() throws Exception {
        knownUser();
        when(configService.saveConfig(eq(userId), any())).thenThrow(new RuntimeException("secret-ish internal detail"));

        mvc(dataSourceController())
                .perform(post("/api/user/data-source-config").principal(auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dataSource\":\"NIGHTSCOUT\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.message").value(containsString("Could not save the data source configuration")))
                .andExpect(jsonPath("$.message").value(not(containsString("internal detail"))));
    }

    @Test
    void failedConfigurationTestIs400WithTheReason() throws Exception {
        knownUser();
        UUID configId = UUID.randomUUID();
        when(configService.testConfig(userId, configId)).thenReturn(false);

        mvc(dataSourceController())
                .perform(post("/api/user/data-source-config/" + configId + "/test").principal(auth))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Configuration test failed")));
    }
}
