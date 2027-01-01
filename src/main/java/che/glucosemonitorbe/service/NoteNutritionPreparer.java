package che.glucosemonitorbe.service;

import che.glucosemonitorbe.dto.CreateNoteRequest;
import che.glucosemonitorbe.dto.UpdateNoteRequest;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Works out a note's nutrition profile before {@link NotesService} opens its transaction (review T1).
 *
 * <p>{@link FoodCompositionService#composeFromText} can call USDA, Open Food Facts and the LLM for
 * every food in the text, which takes seconds. Done inside the save's transaction, a pooled database
 * connection sat idle all that time, and a few saves at once could exhaust the pool for every
 * endpoint. This class runs the lookup with no transaction and hands the result to the save as a
 * client-supplied profile, which NotesService stores as it stands.</p>
 *
 * <p>The outcome is the same as enriching inside the save: the profile and its absorption mode on
 * success; on failure the save skips its own lookup and falls back to DEFAULT_DECAY as before.
 * Deliberately not {@code @Transactional}: call it outside any transaction.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoteNutritionPreparer {

    private final FoodCompositionService foodCompositionService;
    private final NoteRepository noteRepository;
    private final ObjectMapper objectMapper;

    /** For a new note: a lookup unless the client already sent a profile. */
    public void prepare(UUID userId, CreateNoteRequest request) {
        if (hasText(request.getNutritionProfile())) return;
        // A glucometer reading or a correction dose: no carbs, no food list. Its free-text comment
        // ("Glucometer", "Correction") is not a food and must not start a catalog search.
        if (isReadingOrCorrection(request.getDetailedInput(), request.getCarbs(),
                request.getGlucoseValue(), request.getInsulin())) {
            request.setNutritionLookupDone(true);
            return;
        }
        Profile p = compose(userId, request.getDetailedInput(), request.getComment(), request.getCarbs());
        if (p == null) {
            request.setNutritionLookupDone(true);
            return;
        }
        request.setNutritionProfile(p.json());
        request.setAbsorptionMode(p.absorptionMode());
    }

    /**
     * For an edit: a lookup only where the save would do one, i.e. no profile from the client and
     * none stored on the note, from the note's text and carbs as they will be after the edit.
     */
    public void prepare(UUID userId, UUID noteId, UpdateNoteRequest request) {
        if (hasText(request.getNutritionProfile())) return;
        Note existing = noteRepository.findByIdAndUserId(noteId, userId).orElse(null);
        if (existing == null || hasText(existing.getNutritionProfile())) return;
        String detailed = request.getDetailedInput() != null ? request.getDetailedInput() : existing.getDetailedInput();
        String comment = request.getComment() != null ? request.getComment() : existing.getComment();
        Double carbs = request.getCarbs() != null ? request.getCarbs() : existing.getCarbs();
        Double glucose = request.getGlucoseValue() != null ? request.getGlucoseValue() : existing.getGlucoseLevel();
        Double insulin = request.getInsulin() != null ? request.getInsulin() : existing.getInsulin();
        if (isReadingOrCorrection(detailed, carbs, glucose, insulin)) {
            request.setNutritionLookupDone(true);
            return;
        }
        Profile p = compose(userId, detailed, comment, carbs);
        if (p == null) {
            request.setNutritionLookupDone(true);
            return;
        }
        request.setNutritionProfile(p.json());
        request.setAbsorptionMode(p.absorptionMode());
    }

    private Profile compose(UUID userId, String detailed, String comment, Double carbs) {
        try {
            NutritionSnapshot snapshot = foodCompositionService.composeFromText(userId, detailed, comment, carbs);
            return new Profile(objectMapper.writeValueAsString(snapshot), snapshot.getAbsorptionMode());
        } catch (Exception e) {
            log.warn("Nutrition lookup failed for a note of user {}; the note keeps the default absorption: {}",
                    userId, e.toString());
            return null;
        }
    }

    private static boolean isReadingOrCorrection(String detailed, Double carbs, Double glucose, Double insulin) {
        boolean noFood = !hasText(detailed) && (carbs == null || carbs <= 0);
        boolean readingOrDose = glucose != null || (insulin != null && insulin > 0);
        return noFood && readingOrDose;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private record Profile(String json, String absorptionMode) {}
}
