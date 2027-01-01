package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.domain.UserDataSourceConfig;
import che.glucosemonitorbe.dto.NightscoutEntryDto;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.nightscout.NightScoutIntegration;
import che.glucosemonitorbe.service.CgmReadingService;
import che.glucosemonitorbe.service.UserDataSourceConfigService;
import che.glucosemonitorbe.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Regression tests for NightscoutController date-range endpoint covering:
 * - BE-10: GET /api/nightscout/entries/date-range?useStored=true must filter
 *          by date range and not return all stored entries.
 */
@ExtendWith(MockitoExtension.class)
class NightscoutControllerDateRangeTest {

    @Mock
    private NightScoutIntegration nightScoutIntegration;

    @Mock
    private CgmReadingService chartDataService;

    @Mock
    private UserService userService;

    @Mock
    private UserDataSourceConfigService dataSourceConfigService;

    @InjectMocks
    private NightscoutController nightscoutController;

    private MockMvc mockMvc;
    private Authentication auth;
    private UUID userId;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(nightscoutController).build();

        userId = UUID.randomUUID();
        UserDto mockUser = UserDto.builder()
                .id(userId)
                .username("testuser")
                .build();
        when(userService.getUserByUsername("testuser")).thenReturn(mockUser);

        auth = new UsernamePasswordAuthenticationToken(
                "testuser", null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    // -- BE-10: date-range filter for stored entries ---------------------------

    // -- /api/nightscout/chart-data - since param routing -------------------------

    /**
     * When ?since=<epochMs> is supplied, the controller must delegate to
     * getChartDataAsEntriesSince (incremental fetch) rather than getLatestEntries.
     */
    @Test
    void chartData_withSinceParam_callsEntriesSince() throws Exception {
        long sinceMs = 1640998800000L;
        NightscoutEntryDto entry = new NightscoutEntryDto("llu-new", 130, sinceMs + 300_000L,
                null, 4, "Flat", "dev", "sgv", 0, null);
        when(chartDataService.getChartDataAsEntriesSince(userId, sinceMs)).thenReturn(List.of(entry));
        when(dataSourceConfigService.getActiveConfigEntity(userId, UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP))
                .thenReturn(Optional.empty());

        MvcResult result = mockMvc.perform(get("/api/nightscout/chart-data")
                        .principal(auth)
                        .param("since", String.valueOf(sinceMs)))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("llu-new");
        verify(chartDataService).getChartDataAsEntriesSince(userId, sinceMs);
        verify(chartDataService, never()).getLatestEntries(any(UUID.class), anyInt(), any());
    }

    /**
     * Without ?since, the controller asks the service for the newest `count` points (default 100)
     * instead of loading the whole history and trimming it.
     */
    @Test
    void chartData_withoutSince_readsOnlyTheLatestCount() throws Exception {
        List<NightscoutEntryDto> latest = List.of(
                new NightscoutEntryDto("e1", 120, 1000L, null, 4, "Flat", "dev", "sgv", 0, null),
                new NightscoutEntryDto("e2", 130, 2000L, null, 4, "Flat", "dev", "sgv", 0, null)
        );
        when(chartDataService.getLatestEntries(userId, 100, null)).thenReturn(latest);
        when(dataSourceConfigService.getActiveConfigEntity(userId, UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP))
                .thenReturn(Optional.empty());

        MvcResult result = mockMvc.perform(get("/api/nightscout/chart-data")
                        .principal(auth))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("e1").contains("e2");
        verify(chartDataService).getLatestEntries(userId, 100, null);
        verify(chartDataService, never()).getChartDataAsEntriesSince(any(UUID.class), any(Long.class));
    }

    /** A LibreLinkUp user's full fetch reads only the scheduler's own readings (id prefix llu-). */
    @Test
    void chartData_withoutSince_libreUserReadsOnlyLluReadings() throws Exception {
        when(chartDataService.getLatestEntries(userId, 50, "llu-")).thenReturn(List.of(
                new NightscoutEntryDto("llu-1", 110, 1000L, null, 4, "Flat", "dev", "sgv", 0, null)));
        when(dataSourceConfigService.getActiveConfigEntity(userId, UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP))
                .thenReturn(Optional.of(new UserDataSourceConfig()));

        MvcResult result = mockMvc.perform(get("/api/nightscout/chart-data")
                        .principal(auth).param("count", "50"))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).contains("llu-1");
        verify(chartDataService).getLatestEntries(userId, 50, "llu-");
    }

    /**
     * With ?since, the count cap must NOT be applied (incremental fetches are
     * already bounded by the timestamp predicate in the DB query).
     */
    @Test
    void chartData_withSince_doesNotCapCount() throws Exception {
        long sinceMs = 1000L;
        // Build 150 entries - more than the default count=100
        List<NightscoutEntryDto> manyEntries = new java.util.ArrayList<>();
        for (int i = 0; i < 150; i++) {
            manyEntries.add(new NightscoutEntryDto("id-" + i, 100 + i, sinceMs + i * 1000L,
                    null, 4, "Flat", "dev", "sgv", 0, null));
        }
        when(chartDataService.getChartDataAsEntriesSince(userId, sinceMs)).thenReturn(manyEntries);
        when(dataSourceConfigService.getActiveConfigEntity(userId, UserDataSourceConfig.DataSourceType.LIBRE_LINK_UP))
                .thenReturn(Optional.empty());

        MvcResult result = mockMvc.perform(get("/api/nightscout/chart-data")
                        .principal(auth)
                        .param("since", String.valueOf(sinceMs)))
                .andExpect(status().isOk())
                .andReturn();

        // All 150 entries must be present - the count cap only applies to full fetches
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.List<?> parsed = mapper.readValue(result.getResponse().getContentAsString(), java.util.List.class);
        assertThat(parsed).hasSize(150);
    }
}
