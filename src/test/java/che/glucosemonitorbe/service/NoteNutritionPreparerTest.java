package che.glucosemonitorbe.service;

import che.glucosemonitorbe.dto.CreateNoteRequest;
import che.glucosemonitorbe.dto.UpdateNoteRequest;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NoteNutritionPreparerTest {

    @Mock FoodCompositionService foodCompositionService;
    @Mock NoteRepository noteRepository;

    private NoteNutritionPreparer preparer;
    private final UUID userId = UUID.randomUUID();
    private final UUID noteId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        preparer = new NoteNutritionPreparer(foodCompositionService, noteRepository, new ObjectMapper());
    }

    private static NutritionSnapshot snapshot(String mode) {
        NutritionSnapshot s = new NutritionSnapshot();
        s.setAbsorptionMode(mode);
        s.setTotalCarbs(40.0);
        return s;
    }

    @Test
    void createWithoutProfileGetsTheLookedUpProfileAndMode() {
        CreateNoteRequest r = new CreateNoteRequest();
        r.setDetailedInput("rice 150g");
        r.setCarbs(40.0);
        when(foodCompositionService.composeFromText(userId, "rice 150g", null, 40.0)).thenReturn(snapshot("SLOW"));

        preparer.prepare(userId, r);

        assertThat(r.getNutritionProfile()).contains("\"absorptionMode\":\"SLOW\"");
        assertThat(r.getAbsorptionMode()).isEqualTo("SLOW");
        assertThat(r.isNutritionLookupDone()).isFalse();
    }

    @Test
    void createOfANoteWithNoFoodLooksNothingUp() {
        // A glucometer reading or a correction carries no carbs and no food list; the comment is
        // not a food, and a catalog search on it scans millions of products.
        CreateNoteRequest r = new CreateNoteRequest();
        r.setComment("Glucometer");
        r.setCarbs(0.0);
        r.setGlucoseValue(3.8);

        preparer.prepare(userId, r);

        verifyNoInteractions(foodCompositionService);
        assertThat(r.getNutritionProfile()).isNull();
        assertThat(r.isNutritionLookupDone()).isTrue();
    }

    @Test
    void createOfACorrectionDoseLooksNothingUp() {
        CreateNoteRequest r = new CreateNoteRequest();
        r.setComment("Correction");
        r.setInsulin(3.0);

        preparer.prepare(userId, r);

        verifyNoInteractions(foodCompositionService);
        assertThat(r.isNutritionLookupDone()).isTrue();
    }

    @Test
    void createWithAFoodListAndNoLoggedCarbsStillLooksTheFoodUp() {
        CreateNoteRequest r = new CreateNoteRequest();
        r.setDetailedInput("rice 150g");
        when(foodCompositionService.composeFromText(userId, "rice 150g", null, null)).thenReturn(snapshot("SLOW"));

        preparer.prepare(userId, r);

        assertThat(r.getAbsorptionMode()).isEqualTo("SLOW");
    }

    @Test
    void createWithAClientProfileLooksNothingUp() {
        CreateNoteRequest r = new CreateNoteRequest();
        r.setNutritionProfile("{\"totalCarbs\":10}");

        preparer.prepare(userId, r);

        verifyNoInteractions(foodCompositionService);
        assertThat(r.getNutritionProfile()).isEqualTo("{\"totalCarbs\":10}");
    }

    @Test
    void aFailedLookupIsMarkedSoTheSaveDoesNotRetryIt() {
        CreateNoteRequest r = new CreateNoteRequest();
        r.setComment("pizza");
        when(foodCompositionService.composeFromText(any(), any(), anyString(), any()))
                .thenThrow(new RuntimeException("OFF timed out"));

        preparer.prepare(userId, r);

        assertThat(r.isNutritionLookupDone()).isTrue();
        assertThat(r.getNutritionProfile()).isNull();
    }

    @Test
    void updateOfANoteThatHasAProfileLooksNothingUp() {
        Note existing = new Note();
        existing.setNutritionProfile("{\"totalCarbs\":10}");
        when(noteRepository.findByIdAndUserId(noteId, userId)).thenReturn(Optional.of(existing));

        preparer.prepare(userId, noteId, new UpdateNoteRequest());

        verifyNoInteractions(foodCompositionService);
    }

    @Test
    void updateLooksUpTheTextAsItWillBeAfterTheEdit() {
        Note existing = new Note();
        existing.setDetailedInput("bread 50g");
        existing.setComment("old comment");
        existing.setCarbs(25.0);
        when(noteRepository.findByIdAndUserId(noteId, userId)).thenReturn(Optional.of(existing));
        when(foodCompositionService.composeFromText(userId, "bread 50g", "new comment", 30.0))
                .thenReturn(snapshot("MEDIUM"));
        UpdateNoteRequest r = new UpdateNoteRequest();
        r.setComment("new comment");
        r.setCarbs(30.0);

        preparer.prepare(userId, noteId, r);

        assertThat(r.getAbsorptionMode()).isEqualTo("MEDIUM");
        assertThat(r.getNutritionProfile()).contains("MEDIUM");
    }

    @Test
    void updateOfAGlucometerReadingLooksNothingUp() {
        Note existing = new Note();
        existing.setComment("Glucometer");
        existing.setCarbs(0.0);
        existing.setGlucoseLevel(3.8);
        when(noteRepository.findByIdAndUserId(noteId, userId)).thenReturn(Optional.of(existing));
        UpdateNoteRequest r = new UpdateNoteRequest();
        r.setGlucoseValue(4.1);

        preparer.prepare(userId, noteId, r);

        verifyNoInteractions(foodCompositionService);
        assertThat(r.isNutritionLookupDone()).isTrue();
    }

    @Test
    void updateOfAMissingNoteLooksNothingUp() {
        when(noteRepository.findByIdAndUserId(noteId, userId)).thenReturn(Optional.empty());

        preparer.prepare(userId, noteId, new UpdateNoteRequest());

        verify(foodCompositionService, never()).composeFromText(any(), any(), any(), any());
    }
}
