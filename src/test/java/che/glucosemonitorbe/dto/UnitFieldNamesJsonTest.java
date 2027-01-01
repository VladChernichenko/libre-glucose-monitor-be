package che.glucosemonitorbe.dto;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Transition to field names that carry their unit: responses send the old and the new name, requests
 * accept either, so a client on either side of the rename keeps working.
 */
class UnitFieldNamesJsonTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    @Test
    void noteDto_sendsOldAndNewNames() throws Exception {
        NoteDto dto = new NoteDto();
        dto.setCarbs(45.0);
        dto.setInsulin(4.5);
        dto.setGlucoseValue(7.2);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(dto));

        assertThat(json.get("carbs").asDouble()).isEqualTo(45.0);
        assertThat(json.get("carbsGrams").asDouble()).isEqualTo(45.0);
        assertThat(json.get("insulin").asDouble()).isEqualTo(4.5);
        assertThat(json.get("insulinUnits").asDouble()).isEqualTo(4.5);
        assertThat(json.get("glucoseValue").asDouble()).isEqualTo(7.2);
        assertThat(json.get("glucoseMmolL").asDouble()).isEqualTo(7.2);
    }

    @Test
    void noteDto_readsItsOwnOutputBack() throws Exception {
        NoteDto dto = new NoteDto();
        dto.setCarbs(30.0);
        dto.setInsulin(3.0);
        dto.setGlucoseValue(6.1);

        NoteDto back = mapper.readValue(mapper.writeValueAsString(dto), NoteDto.class);

        assertThat(back.getCarbs()).isEqualTo(30.0);
        assertThat(back.getInsulin()).isEqualTo(3.0);
        assertThat(back.getGlucoseValue()).isEqualTo(6.1);
    }

    @Test
    void createNoteRequest_acceptsNewNames() throws Exception {
        CreateNoteRequest r = mapper.readValue(
                "{\"carbsGrams\":40,\"insulinUnits\":4,\"glucoseMmolL\":8.3}", CreateNoteRequest.class);
        assertThat(r.getCarbs()).isEqualTo(40.0);
        assertThat(r.getInsulin()).isEqualTo(4.0);
        assertThat(r.getGlucoseValue()).isEqualTo(8.3);
    }

    @Test
    void createNoteRequest_stillAcceptsOldNames() throws Exception {
        CreateNoteRequest r = mapper.readValue(
                "{\"carbs\":40,\"insulin\":4,\"glucoseLevel\":8.3}", CreateNoteRequest.class);
        assertThat(r.getCarbs()).isEqualTo(40.0);
        assertThat(r.getInsulin()).isEqualTo(4.0);
        assertThat(r.getGlucoseValue()).isEqualTo(8.3);
    }

    @Test
    void updateNoteRequest_acceptsNewNames() throws Exception {
        UpdateNoteRequest r = mapper.readValue(
                "{\"carbsGrams\":12,\"insulinUnits\":1.5,\"glucoseMmolL\":5.5}", UpdateNoteRequest.class);
        assertThat(r.getCarbs()).isEqualTo(12.0);
        assertThat(r.getInsulin()).isEqualTo(1.5);
        assertThat(r.getGlucoseValue()).isEqualTo(5.5);
    }

    @Test
    void userSettings_sendsOldAndNewNames_andAcceptsBoth() throws Exception {
        UserSettingsDTO dto = new UserSettingsDTO();
        dto.setCarbHalfLife(45);
        dto.setMaxCOBDuration(240);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(dto));
        assertThat(json.get("carbHalfLife").asInt()).isEqualTo(45);
        assertThat(json.get("carbHalfLifeMinutes").asInt()).isEqualTo(45);
        assertThat(json.get("maxCOBDuration").asInt()).isEqualTo(240);
        assertThat(json.get("maxCobDurationMinutes").asInt()).isEqualTo(240);

        UserSettingsDTO fromNew = mapper.readValue(
                "{\"carbHalfLifeMinutes\":50,\"maxCobDurationMinutes\":180}", UserSettingsDTO.class);
        assertThat(fromNew.getCarbHalfLife()).isEqualTo(50);
        assertThat(fromNew.getMaxCOBDuration()).isEqualTo(180);

        UserSettingsDTO fromOld = mapper.readValue(
                "{\"carbHalfLife\":50,\"maxCOBDuration\":180}", UserSettingsDTO.class);
        assertThat(fromOld.getCarbHalfLife()).isEqualTo(50);
        assertThat(fromOld.getMaxCOBDuration()).isEqualTo(180);

        UserSettingsDTO roundTrip = mapper.readValue(mapper.writeValueAsString(dto), UserSettingsDTO.class);
        assertThat(roundTrip.getCarbHalfLife()).isEqualTo(45);
        assertThat(roundTrip.getMaxCOBDuration()).isEqualTo(240);
    }
}
