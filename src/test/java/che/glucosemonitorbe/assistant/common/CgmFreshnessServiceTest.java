package che.glucosemonitorbe.assistant.common;

import che.glucosemonitorbe.domain.GlucoseConversion;
import che.glucosemonitorbe.domain.CgmReading;
import che.glucosemonitorbe.dto.LibreUpstreamStatusDTO;
import che.glucosemonitorbe.repository.CgmReadingRepository;
import che.glucosemonitorbe.service.LibreLinkUpSyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TimeZone;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CgmFreshnessServiceTest {

    private static final Instant NOW = Instant.parse("2026-10-30T12:00:00Z");

    private final CgmReadingRepository readings = mock(CgmReadingRepository.class);
    private final LibreLinkUpSyncService libre = mock(LibreLinkUpSyncService.class);
    private final UUID userId = UUID.randomUUID();
    private CgmFreshnessService service;

    @BeforeEach
    void setUp() {
        service = new CgmFreshnessService(readings, libre);
        when(libre.upstreamStatus(userId)).thenReturn(new LibreUpstreamStatusDTO(true, "CLOSED", null));
    }

    private void newestReadingAgeMinutes(int minutes) {
        long ts = NOW.minus(Duration.ofMinutes(minutes)).toEpochMilli();
        when(readings.findFirstByUserIdOrderByDateTimestampDesc(userId)).thenReturn(Optional.of(
                CgmReading.builder().userId(userId).sgv(126).dateTimestamp(ts).trend(4).direction("Flat").build()));
    }

    @Test
    @DisplayName("a 14-minute-old reading is fresh")
    void freshWhenReadingIs14MinOld() {
        newestReadingAgeMinutes(14);
        Optional<CgmReadingDTO> r = service.freshReading(userId, NOW);
        assertThat(r).isPresent();
        assertThat(r.get().mmol()).isCloseTo(126 / GlucoseConversion.MGDL_PER_MMOL, within(1e-9));
        assertThat(r.get().timestamp()).isEqualTo(LocalDateTime.ofInstant(NOW.minus(Duration.ofMinutes(14)), ZoneOffset.UTC));
    }

    @Test
    @DisplayName("a 16-minute-old reading is stale")
    void staleWhenReadingIs16MinOld() {
        newestReadingAgeMinutes(16);
        assertThat(service.freshReading(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("a recent reading is stale when LibreLinkUp upstream is down")
    void staleWhenUpstreamDown() {
        newestReadingAgeMinutes(2);
        when(libre.upstreamStatus(userId)).thenReturn(new LibreUpstreamStatusDTO(false, "OPEN", 120L));
        assertThat(service.freshReading(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("no readings at all is stale")
    void staleWhenNoReadings() {
        when(readings.findFirstByUserIdOrderByDateTimestampDesc(userId)).thenReturn(Optional.empty());
        assertThat(service.freshReading(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("freshness does not depend on the JVM default time zone")
    void freshnessIsIndependentOfJvmZone() {
        TimeZone original = TimeZone.getDefault();
        try {
            for (String zone : new String[] {"Asia/Dubai", "America/Los_Angeles"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                newestReadingAgeMinutes(14);
                assertThat(service.freshReading(userId, NOW)).as("14 min in " + zone).isPresent();
                newestReadingAgeMinutes(16);
                assertThat(service.freshReading(userId, NOW)).as("16 min in " + zone).isEmpty();
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    @DisplayName("the trend is the slope from the reading about 15 minutes before the newest one")
    void trendFromTheReadingFifteenMinutesEarlier() {
        long newest = NOW.minus(Duration.ofMinutes(2)).toEpochMilli();
        long earlier = newest - Duration.ofMinutes(14).toMillis();
        when(readings.findFirstByUserIdOrderByDateTimestampDesc(userId)).thenReturn(Optional.of(
                CgmReading.builder().userId(userId).sgv(151).dateTimestamp(newest).build()));
        long target = newest - Duration.ofMinutes(15).toMillis();
        when(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(
                userId, target - 300_000L, target + 300_000L))
                .thenReturn(List.of(
                        CgmReading.builder().userId(userId).sgv(90).dateTimestamp(target - 280_000L).build(),
                        CgmReading.builder().userId(userId).sgv(126).dateTimestamp(earlier).build()));

        // 151 - 126 = 25 mg/dL over 14 min, from the reading nearest the 15-minute mark
        assertThat(service.freshTrendMmolPerMin(userId, NOW).getAsDouble())
                .isCloseTo(25.0 / GlucoseConversion.MGDL_PER_MMOL / 14.0, within(1e-9));
    }

    /** A valid stored reading 15 minutes before the newest one, whatever window is asked for. */
    private void earlierReadingExists() {
        long newest = readings.findFirstByUserIdOrderByDateTimestampDesc(userId).orElseThrow().getDateTimestamp();
        when(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(eq(userId), anyLong(), anyLong()))
                .thenReturn(List.of(CgmReading.builder().userId(userId).sgv(108)
                        .dateTimestamp(newest - Duration.ofMinutes(15).toMillis()).build()));
    }

    @Test
    @DisplayName("no trend from a stale newest reading, even with an earlier one to pair it with")
    void noTrendFromAStaleReading() {
        newestReadingAgeMinutes(16);
        earlierReadingExists();
        assertThat(service.freshTrendMmolPerMin(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("no trend while upstream is down, even with a fresh pair of readings")
    void noTrendWhileUpstreamIsDown() {
        newestReadingAgeMinutes(2);
        earlierReadingExists();
        when(libre.upstreamStatus(userId)).thenReturn(new LibreUpstreamStatusDTO(false, "OPEN", 120L));
        assertThat(service.freshTrendMmolPerMin(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("no trend without an earlier reading")
    void noTrendWithoutAnEarlierReading() {
        newestReadingAgeMinutes(2);
        assertThat(service.freshTrendMmolPerMin(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("the recent slope is from the reading about 5 minutes before the newest one")
    void recentSlopeFromTheReadingFiveMinutesEarlier() {
        long newest = NOW.minus(Duration.ofMinutes(1)).toEpochMilli();
        when(readings.findFirstByUserIdOrderByDateTimestampDesc(userId)).thenReturn(Optional.of(
                CgmReading.builder().userId(userId).sgv(200).dateTimestamp(newest).build()));
        long target = newest - Duration.ofMinutes(5).toMillis();
        when(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(
                userId, target - 120_000L, target + 120_000L))
                .thenReturn(List.of(
                        CgmReading.builder().userId(userId).sgv(170).dateTimestamp(target - 110_000L).build(),
                        CgmReading.builder().userId(userId).sgv(198)
                                .dateTimestamp(newest - Duration.ofMinutes(6).toMillis()).build()));

        // 200 - 198 = 2 mg/dL over 6 min: the rise has levelled off, whatever the 15-minute trend says
        assertThat(service.freshRecentTrendMmolPerMin(userId, NOW).getAsDouble())
                .isCloseTo(2.0 / GlucoseConversion.MGDL_PER_MMOL / 6.0, within(1e-9));
    }

    @Test
    @DisplayName("no recent slope without a reading 3 to 7 minutes before the newest, or from a stale one")
    void noRecentSlopeWithoutAPartnerOrFromAStaleReading() {
        newestReadingAgeMinutes(2);
        assertThat(service.freshRecentTrendMmolPerMin(userId, NOW)).isEmpty();

        newestReadingAgeMinutes(16);
        earlierReadingExists();
        assertThat(service.freshRecentTrendMmolPerMin(userId, NOW)).isEmpty();
    }

    // -- newest reading age, regardless of upstream (drives the app's stale banner) ----------

    @Test
    @DisplayName("the newest reading's time is reported whatever its age, and LibreLinkUp is not consulted")
    void newestReadingAtIgnoresAgeAndUpstream() {
        newestReadingAgeMinutes(55);
        when(libre.upstreamStatus(userId)).thenReturn(new LibreUpstreamStatusDTO(false, "OPEN", 30L));

        assertThat(service.newestReadingAt(userId)).contains(NOW.minus(Duration.ofMinutes(55)).toEpochMilli());
    }

    @Test
    @DisplayName("readings are stale past 15 minutes and when there is none at all")
    void isStaleFollowsTheDoseSuggestionLimit() {
        long fourteen = NOW.minus(Duration.ofMinutes(14)).toEpochMilli();
        long sixteen = NOW.minus(Duration.ofMinutes(16)).toEpochMilli();

        assertThat(CgmFreshnessService.isStale(Optional.of(fourteen), NOW)).isFalse();
        assertThat(CgmFreshnessService.isStale(Optional.of(sixteen), NOW)).isTrue();
        assertThat(CgmFreshnessService.isStale(Optional.empty(), NOW)).isTrue();
    }

    @Test
    @DisplayName("recent low: the lowest reading in the lookback before the fresh newest one")
    void recentLow_lowestInWindow() {
        newestReadingAgeMinutes(2);
        long newestMs = NOW.minus(Duration.ofMinutes(2)).toEpochMilli();
        long fromMs = newestMs - Duration.ofMinutes(120).toMillis();
        when(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(userId, fromMs, newestMs)).thenReturn(List.of(
                CgmReading.builder().userId(userId).sgv(140).dateTimestamp(fromMs + 60_000).build(),
                CgmReading.builder().userId(userId).sgv(77).dateTimestamp(newestMs - 50 * 60_000).build(),
                CgmReading.builder().userId(userId).sgv(null).dateTimestamp(newestMs - 40 * 60_000).build(),
                CgmReading.builder().userId(userId).sgv(164).dateTimestamp(newestMs).build()));
        assertThat(service.recentLowMmol(userId, NOW, Duration.ofMinutes(120)).getAsDouble())
                .isCloseTo(77 / GlucoseConversion.MGDL_PER_MMOL, within(1e-9));
    }

    @Test
    @DisplayName("recent low: empty when the newest reading is stale")
    void recentLow_emptyWhenStale() {
        newestReadingAgeMinutes(16);
        assertThat(service.recentLowMmol(userId, NOW, Duration.ofMinutes(120))).isEmpty();
    }

    // -- trend as of a past instant (replay) --------------------------------------------------

    /** Stored readings answered by range, as the repository does; the newest one overall is the last. */
    private void stored(CgmReading... rows) {
        when(readings.findFirstByUserIdOrderByDateTimestampDesc(userId)).thenReturn(Optional.of(rows[rows.length - 1]));
        when(readings.findByUserIdAndDateTimestampBetweenOrderByDateTimestampAsc(eq(userId), anyLong(), anyLong()))
                .thenAnswer(i -> java.util.Arrays.stream(rows)
                        .filter(r -> r.getDateTimestamp() >= i.<Long>getArgument(1)
                                && r.getDateTimestamp() <= i.<Long>getArgument(2)).toList());
    }

    private CgmReading at(int minutesFromNow, Integer sgv) {
        return CgmReading.builder().userId(userId).sgv(sgv)
                .dateTimestamp(NOW.plus(Duration.ofMinutes(minutesFromNow)).toEpochMilli()).build();
    }

    @Test
    @DisplayName("the trend at a past instant ignores every later reading")
    void trendAtIgnoresLaterReadings() {
        stored(at(-16, 100), at(-6, 124), at(-1, 130), at(1, 300), at(5, 320), at(180, 60));

        assertThat(service.trendAt(userId, NOW).getAsDouble()).isCloseTo(30.0 / GlucoseConversion.MGDL_PER_MMOL / 15.0, within(1e-9));
        assertThat(service.recentTrendAt(userId, NOW).getAsDouble()).isCloseTo(6.0 / GlucoseConversion.MGDL_PER_MMOL / 5.0, within(1e-9));
    }

    @Test
    @DisplayName("no trend at a past instant when the newest reading before it is over 15 minutes old")
    void trendAtIsEmptyWhenNewestBeforeAtIsStale() {
        stored(at(-31, 100), at(-21, 110), at(-16, 130), at(1, 140), at(6, 150));

        assertThat(service.trendAt(userId, NOW)).isEmpty();
        assertThat(service.recentTrendAt(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("the trend at a past instant does not depend on LibreLinkUp being up today")
    void trendAtIgnoresTheCurrentUpstreamStatus() {
        stored(at(-16, 100), at(-1, 130));
        when(libre.upstreamStatus(userId)).thenReturn(new LibreUpstreamStatusDTO(false, "OPEN", 120L));

        assertThat(service.trendAt(userId, NOW)).isPresent();
    }

    private CgmReading at(int minutesFromNow, Integer sgv, Duration storedFromNow) {
        CgmReading r = at(minutesFromNow, sgv);
        r.setCreatedAt(NOW.plus(storedFromNow));
        return r;
    }

    @Test
    @DisplayName("the trend at a past instant ignores readings synced only after it")
    void trendAtIgnoresReadingsStoredLater() {
        Duration late = Duration.ofMinutes(3);
        stored(at(-20, 100, Duration.ofMinutes(-19)), at(-10, 120, Duration.ofMinutes(-9)),
                at(-5, 130, Duration.ZERO), at(-1, 200, late));

        // The newest known then is the one 5 min before, not the one 1 min before.
        assertThat(service.trendAt(userId, NOW).getAsDouble()).isCloseTo(30.0 / GlucoseConversion.MGDL_PER_MMOL / 15.0, within(1e-9));
        assertThat(service.recentTrendAt(userId, NOW).getAsDouble()).isCloseTo(10.0 / GlucoseConversion.MGDL_PER_MMOL / 5.0, within(1e-9));
    }

    @Test
    @DisplayName("the trend's earlier reading must have been stored by then too")
    void trendAtIgnoresAnEarlierReadingStoredLater() {
        stored(at(-16, 100, Duration.ofMinutes(3)), at(-1, 130, Duration.ofMinutes(-1)));

        assertThat(service.trendAt(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("no trend when a sync gap was filled only later, up to a day")
    void trendAtIsEmptyWhenTheGapWasFilledLater() {
        stored(at(-16, 100, Duration.ofHours(12)), at(-1, 130, Duration.ofHours(12)));

        assertThat(service.trendAt(userId, NOW)).isEmpty();
    }

    @Test
    @DisplayName("history imported long after its reading times keeps its trend")
    void trendAtKeepsImportedHistory() {
        stored(at(-16, 100, Duration.ofDays(20)), at(-1, 130, Duration.ofDays(20)));

        assertThat(service.trendAt(userId, NOW).getAsDouble()).isCloseTo(30.0 / GlucoseConversion.MGDL_PER_MMOL / 15.0, within(1e-9));
    }

    @Test
    @DisplayName("the live trend uses every stored reading, whenever it was stored")
    void liveTrendIgnoresTheStoredTime() {
        stored(at(-16, 100, Duration.ofMinutes(3)), at(-1, 130, Duration.ofMinutes(3)));

        assertThat(service.freshTrendMmolPerMin(userId, NOW)).isPresent();
    }
}
