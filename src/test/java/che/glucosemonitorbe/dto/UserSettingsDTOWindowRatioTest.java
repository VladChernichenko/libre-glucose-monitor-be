package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.sick.SickProfile;
import che.glucosemonitorbe.sick.SickSeverity;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.assertj.core.api.Assertions.within;

class UserSettingsDTOWindowRatioTest {

    private static final LocalDateTime SICK_FROM = LocalDateTime.of(2026, 11, 10, 8, 0);
    private static final LocalDateTime INSIDE_AT_9 = LocalDateTime.of(2026, 11, 10, 9, 0);   // breakfast, inside the span
    private static final LocalDateTime OUTSIDE_AT_8 = LocalDateTime.of(2026, 11, 5, 8, 0);   // breakfast, before the span

    private static UserSettingsDTO settings() {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setAllWindowIsf(1.0);
        s.setCsfFromRatio(MealWindow.BREAKFAST, 8.0);
        s.setCsfFromRatio(MealWindow.LUNCH, 10.0);
        s.setCsfFromRatio(MealWindow.DINNER, 12.0);
        s.setCsfFromRatio(MealWindow.NIGHT, 10.0);
        return s;
    }

    @Test
    void eachWindowHasItsOwnRatio() {
        UserSettingsDTO s = settings();

        assertThat(s.getWindowGramsPerUnit(LocalDateTime.of(2026, 11, 25, 8, 0))).isEqualTo(8.0);
        assertThat(s.getWindowGramsPerUnit(LocalDateTime.of(2026, 11, 25, 12, 0))).isEqualTo(10.0);
        assertThat(s.getWindowGramsPerUnit(MealWindow.DINNER)).isEqualTo(12.0);
        assertThat(s.getWindowGramsPerUnit(MealWindow.NIGHT)).isEqualTo(10.0);
    }

    @Test
    void effectiveRatioIsTheWindowRatioScaledWhileSick() {
        UserSettingsDTO sick = settings().withSickProfile(new SickProfile(List.of(new SickProfile.Span(
                SICK_FROM, null, SICK_FROM.plusHours(20), SickSeverity.MODERATE)), null));

        assertThat(sick.getEffectiveGramsPerUnit(INSIDE_AT_9)).isCloseTo(5.6, within(1e-9));
        assertThat(sick.getEffectiveGramsPerUnit(OUTSIDE_AT_8)).isEqualTo(8.0);
    }

    @Test
    void byWindowMapCarriesEveryWindow() {
        assertThat(settings().getEffectiveGramsPerUnitByWindow(LocalDateTime.of(2026, 11, 25, 8, 0)))
                .containsEntry(MealWindow.BREAKFAST, 8.0).containsEntry(MealWindow.LUNCH, 10.0)
                .containsEntry(MealWindow.DINNER, 12.0).containsEntry(MealWindow.NIGHT, 10.0);
    }

    @Test
    void anUnsetWindowHasNoRatioAndNoOtherWindowStandsIn() {
        UserSettingsDTO s = settings();
        s.setCsfFromRatio(MealWindow.LUNCH, null);
        LocalDateTime noon = LocalDateTime.of(2026, 11, 25, 12, 0);

        assertThat(s.getWindowGramsPerUnit(MealWindow.LUNCH)).isNull();
        assertThat(s.getWindowGramsPerUnit(noon)).isNull();
        assertThat(s.getEffectiveGramsPerUnit(noon)).isNull();
        assertThat(s.getEffectiveGramsPerUnitByWindow(noon)).doesNotContainKey(MealWindow.LUNCH).hasSize(3);
        assertThat(s.getWindowGramsPerUnit((LocalDateTime) null)).as("no time, no window").isNull();
    }

    @Test
    void noRatioAnywhereStaysNull() {
        UserSettingsDTO bare = new UserSettingsDTO();

        assertThat(bare.getWindowGramsPerUnit(MealWindow.LUNCH)).isNull();
        assertThat(bare.getEffectiveGramsPerUnit(LocalDateTime.of(2026, 11, 25, 12, 0))).isNull();
        assertThat(bare.getEffectiveGramsPerUnitByWindow(LocalDateTime.of(2026, 11, 25, 12, 0))).isEmpty();
    }

    @Test
    void removedRatioKeysAreIgnoredOnInputAndAbsentFromOutput() throws Exception {
        // Spring Boot's mapper ignores unknown properties; mirror it (the HTTP path is CarbRatioWindowE2ETest).
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        UserSettingsDTO read = mapper.readValue("{\"gramsPerUnit\":12.0,\"carbRatio\":7.0,\"gramsPerUnitBreakfast\":8.0,"
                + "\"gramsPerUnitLunch\":8.0,\"gramsPerUnitDinner\":8.0,\"gramsPerUnitNight\":8.0}", UserSettingsDTO.class);

        assertThat(read.getGramsPerUnitLunch()).as("the calculated ratio is never read from input").isNull();
        String json = mapper.writeValueAsString(read);
        assertThat(mapper.readTree(json).has("gramsPerUnit")).isFalse();
        assertThat(mapper.readTree(json).has("carbRatio")).isFalse();
    }

    @Test
    void windowRatiosAreSerialisedButTheMapIsNot() throws Exception {
        String json = new ObjectMapper().findAndRegisterModules().writeValueAsString(settings());

        assertThat(json).contains("\"gramsPerUnitBreakfast\":8.0").doesNotContain("effectiveGramsPerUnitByWindow");
    }

    @Test
    void ratioIsCalculatedFromWindowIsfAndCsf() {
        var s = new UserSettingsDTO(); s.setAllWindowIsf(1.0); s.setIsfDinner(0.79);
        s.setCsfBreakfast(2.0); s.setCsfDinner(1.13);
        assertEquals(5.0, s.getWindowGramsPerUnit(MealWindow.BREAKFAST), 1e-9);   // base ISF used
        assertEquals(6.99, s.getWindowGramsPerUnit(MealWindow.DINNER), 0.01);
        assertNull(s.getWindowGramsPerUnit(MealWindow.LUNCH));                    // no CSF
    }

    @Test
    void setCsfFromRatioRoundTrips() {
        var s = new UserSettingsDTO(); s.setAllWindowIsf(1.0);
        s.setCsfFromRatio(MealWindow.NIGHT, 8.0);
        assertEquals(1.25, s.getCsfNight(), 1e-9);
        assertEquals(8.0, s.getWindowGramsPerUnit(MealWindow.NIGHT), 1e-9);
    }

    @Test
    void jsonExposesCalculatedRatioAndIgnoresItOnInput() throws Exception {
        var om = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        var s = new UserSettingsDTO(); s.setAllWindowIsf(1.0); s.setCsfLunch(2.0);
        assertEquals(5.0, om.readTree(om.writeValueAsString(s)).get("gramsPerUnitLunch").asDouble(), 1e-9);
        var in = om.readValue("{\"csfLunch\":1.0,\"gramsPerUnitLunch\":20}", UserSettingsDTO.class);
        assertEquals(1.0, in.getCsfLunch());
    }
}
