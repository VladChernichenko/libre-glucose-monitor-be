package che.glucosemonitorbe.controller;

import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The offset saved with Nightscout entries is minutes EAST of UTC. The iOS app sends
 * X-Timezone-Offset east-positive (+180 for UTC+3) while the web client sends the JavaScript
 * convention (-180 for UTC+3); the old code negated both, so iOS users got the opposite sign.
 */
class NightscoutClientUtcOffsetTest {

    private static long epochMs(String iso, String zone) {
        return ZonedDateTime.parse(iso).withZoneSameLocal(ZoneId.of(zone)).toInstant().toEpochMilli();
    }

    @Test
    void iosHeaders_useTheZoneId_notTheNegatedOffset() {
        long at = epochMs("2027-01-01T10:00:00Z", "Europe/Moscow");
        assertThat(NightscoutController.clientUtcOffsetMinutes(at, "Europe/Moscow", "180")).isEqualTo(180);
    }

    @Test
    void webHeaders_withoutZoneId_readJavaScriptConvention() {
        long at = epochMs("2027-01-01T10:00:00Z", "Europe/Moscow");
        assertThat(NightscoutController.clientUtcOffsetMinutes(at, null, "-180")).isEqualTo(180);
        assertThat(NightscoutController.clientUtcOffsetMinutes(at, "", "300")).isEqualTo(-300);
    }

    @Test
    void zoneId_givesEachEntryItsOwnOffsetAcrossDst() {
        long winter = epochMs("2027-01-15T12:00:00Z", "Europe/Berlin");
        long summer = epochMs("2027-07-15T12:00:00Z", "Europe/Berlin");
        assertThat(NightscoutController.clientUtcOffsetMinutes(winter, "Europe/Berlin", "60")).isEqualTo(60);
        assertThat(NightscoutController.clientUtcOffsetMinutes(summer, "Europe/Berlin", "60")).isEqualTo(120);
    }

    @Test
    void unparseableZoneId_fallsBackToOffsetHeader() {
        assertThat(NightscoutController.clientUtcOffsetMinutes(0L, "Not/AZone", "-120")).isEqualTo(120);
    }

    @Test
    void noUsableHeader_givesNull() {
        assertThat(NightscoutController.clientUtcOffsetMinutes(0L, null, null)).isNull();
        assertThat(NightscoutController.clientUtcOffsetMinutes(0L, null, "abc")).isNull();
    }
}
