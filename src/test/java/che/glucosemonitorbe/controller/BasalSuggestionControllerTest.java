package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.basal.BasalSuggestionService;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.BasalSuggestionDTO;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BasalSuggestionControllerTest {

    private static final String URL = "/api/basal/suggestion";

    private final BasalSuggestionService service = mock(BasalSuggestionService.class);
    private final FeatureToggleConfig toggles = new FeatureToggleConfig();
    private final UUID userId = UUID.randomUUID();
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken("alice", null);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        toggles.setDigitalTwinEnabled(true);
        toggles.setCoefficientVerificationEnabled(true);
        toggles.setTwinProposalsEnabled(true);
        UserService users = mock(UserService.class);
        when(users.getUserByUsername("alice")).thenReturn(UserDto.builder().id(userId).username("alice").build());
        mockMvc = MockMvcBuilders.standaloneSetup(new BasalSuggestionController(service, toggles, users)).build();
    }

    @Test
    void theJsonTheAppReads() throws Exception {
        when(service.getSuggestion(userId)).thenReturn(new BasalSuggestionDTO(true, "BASAL", 3, List.of(), "RISING",
                20.0, 22, List.of(new BasalSuggestionDTO.Night(LocalDate.of(2026, 12, 19), "RISING", 6.0, 10.0, 11.0))));

        mockMvc.perform(get(URL).principal(auth)).andExpect(status().isOk()).andExpect(content().json("""
                {"show":true,"stage":"BASAL","cleanNights":3,"blockers":[],"verdict":"RISING",
                 "currentUnits":20.0,"proposedUnits":22,
                 "nights":[{"date":"2026-12-19","verdict":"RISING","startMmol":6.0,"endMmol":10.0,"hours":11.0}]}
                """, true));
    }

    @Test
    void missingValuesAreNull() throws Exception {
        when(service.getSuggestion(userId)).thenReturn(new BasalSuggestionDTO(true, "BASAL", 0,
                List.of("sensor_gap", "no_basal_dose"), null, null, null, List.of()));

        mockMvc.perform(get(URL).principal(auth)).andExpect(content().json("""
                {"show":true,"stage":"BASAL","cleanNights":0,"blockers":["sensor_gap","no_basal_dose"],
                 "verdict":null,"currentUnits":null,"proposedUnits":null,"nights":[]}
                """, true));
    }

    @Test
    void flagOffIs404() throws Exception {
        toggles.setTwinProposalsEnabled(false);

        mockMvc.perform(get(URL).principal(auth)).andExpect(status().isNotFound());
        mockMvc.perform(post(URL + "/accept").principal(auth)).andExpect(status().isNotFound());
        mockMvc.perform(post(URL + "/dismiss").principal(auth)).andExpect(status().isNotFound());
        verifyNoInteractions(service);
    }

    @Test
    void acceptAndDismissReachTheService() throws Exception {
        mockMvc.perform(post(URL + "/accept").principal(auth)).andExpect(status().isOk());
        mockMvc.perform(post(URL + "/dismiss").principal(auth)).andExpect(status().isOk());
        verify(service).accept(userId);
        verify(service).dismiss(userId);
    }

    @Test
    void nothingShownIs409() throws Exception {
        doThrow(new IllegalStateException("x")).when(service).accept(userId);
        doThrow(new IllegalStateException("x")).when(service).dismiss(userId);

        mockMvc.perform(post(URL + "/accept").principal(auth)).andExpect(status().isConflict());
        mockMvc.perform(post(URL + "/dismiss").principal(auth)).andExpect(status().isConflict());
    }
}
