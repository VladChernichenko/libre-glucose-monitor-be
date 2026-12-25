package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.domain.RescueCarbProfile;
import che.glucosemonitorbe.entity.Note;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class EmpiricalEventMapperTest {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 10, 12, 10, 30);

    @Test
    void aMealCarriesItsGiAndFlagsAndTheWallClockHour() {
        CarbsEntry entry = CarbsEntry.builder().timestamp(AT).carbs(30.0)
                .estimatedGi(42.0).fattyMeal(true).fruit(true).fat(25.0).build();

        EmpiricalEvent e = EmpiricalEventMapper.carbs(entry);

        assertThat(e.type()).isEqualTo(EmpiricalEvent.Type.MEAL);
        assertThat(e.epochMs()).isEqualTo(EmpiricalEventMapper.epochMs(AT));
        assertThat(e.amount()).isEqualTo(30.0);
        assertThat(e.localHour()).isEqualTo(10.5);
        assertThat(e.gi()).isEqualTo(42.0);
        assertThat(e.fat()).isTrue();
        assertThat(e.fatGrams()).as("the weight of fat, for the glucose it carries").isEqualTo(25.0);
        assertThat(e.fruit()).isTrue();
    }

    @Test
    void aMealWithoutGiOrFlagsStaysNeutral() {
        EmpiricalEvent e = EmpiricalEventMapper.carbs(CarbsEntry.builder().timestamp(AT).carbs(30.0).build());

        assertThat(e.gi()).isNull();
        assertThat(e.fat()).isNull();
        assertThat(e.fatGrams()).as("no fat recorded carries none").isNull();
        assertThat(e.fruit()).isNull();
    }

    @Test
    void aRescueCarbIsFastSugar() {
        CarbsEntry rescue = RescueCarbProfile.mark(CarbsEntry.builder().timestamp(AT).carbs(15.0).build());

        assertThat(EmpiricalEventMapper.carbs(rescue).type()).isEqualTo(EmpiricalEvent.Type.FAST);
    }

    @Test
    void aBolusIsRapidInsulin() {
        EmpiricalEvent e = EmpiricalEventMapper.insulin(InsulinDose.builder().timestamp(AT).units(3.0).build());

        assertThat(e.type()).isEqualTo(EmpiricalEvent.Type.INSULIN);
        assertThat(e.amount()).isEqualTo(3.0);
        assertThat(e.epochMs()).isEqualTo(EmpiricalEventMapper.epochMs(AT));
    }

    @Test
    void anActivityNoteIsAWalkFromItsStartForItsDuration() {
        Note note = new Note();
        note.setType(Note.TYPE_ACTIVITY);
        note.setTimestamp(AT);
        note.setDurationMin(45);

        EmpiricalEvent e = EmpiricalEventMapper.walk(note).orElseThrow();

        assertThat(e.type()).isEqualTo(EmpiricalEvent.Type.WALK);
        assertThat(e.endEpochMs() - e.epochMs()).isEqualTo(45 * 60_000L);
    }

    @Test
    void anActivityWithoutADurationAndANonActivityNoteAreNotWalks() {
        Note noDuration = new Note();
        noDuration.setType(Note.TYPE_ACTIVITY);
        noDuration.setTimestamp(AT);
        Note meal = new Note();
        meal.setTimestamp(AT);
        meal.setDurationMin(45);

        assertThat(EmpiricalEventMapper.walk(noDuration)).isEmpty();
        assertThat(EmpiricalEventMapper.walk(meal)).isEmpty();
    }

    @Test
    @DisplayName("an alcohol-tagged note is one drink; anything else is no drink at all")
    void alcoholTaggedNoteIsOneDrink() {
        Note tagged = new Note();
        tagged.setTimestamp(AT);
        tagged.setContextTags("[\"ALCOHOL\"]");

        EmpiricalEvent e = EmpiricalEventMapper.alcohol(tagged).orElseThrow();
        assertThat(e.type()).isEqualTo(EmpiricalEvent.Type.ALCOHOL);
        assertThat(e.amount())
                .as("the tag says there was a drink, not how many")
                .isEqualTo(EmpiricalEventMapper.DRINKS_PER_TAGGED_NOTE);
        assertThat(e.epochMs()).isEqualTo(EmpiricalEventMapper.epochMs(AT));
        assertThat(e.localHour()).isEqualTo(10.5);

        Note alongsideOthers = new Note();
        alongsideOthers.setTimestamp(AT);
        alongsideOthers.setContextTags("[\"STRESS\",\"ALCOHOL\",\"CAFFEINE\"]");
        assertThat(EmpiricalEventMapper.alcohol(alongsideOthers)).isPresent();
    }

    @Test
    @DisplayName("a note with no alcohol tag, no tags or no timestamp maps to nothing")
    void withoutTheTagThereIsNoDrink() {
        Note other = new Note();
        other.setTimestamp(AT);
        other.setContextTags("[\"CAFFEINE\",\"STRESS\"]");
        assertThat(EmpiricalEventMapper.alcohol(other)).isEmpty();

        Note untagged = new Note();
        untagged.setTimestamp(AT);
        assertThat(EmpiricalEventMapper.alcohol(untagged)).isEmpty();

        Note undated = new Note();
        undated.setContextTags("[\"ALCOHOL\"]");
        assertThat(EmpiricalEventMapper.alcohol(undated)).isEmpty();

        assertThat(EmpiricalEventMapper.alcohol(null)).isEmpty();

        Note malformed = new Note();
        malformed.setTimestamp(AT);
        malformed.setContextTags("not json at all");
        assertThat(EmpiricalEventMapper.alcohol(malformed))
                .as("a malformed array must not throw inside a forecast")
                .isEmpty();
    }
}
