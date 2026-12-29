package che.glucosemonitorbe.service;

import che.glucosemonitorbe.assistant.snapshot.ForecastSnapshotTrigger;
import che.glucosemonitorbe.dto.CreateNoteRequest;
import che.glucosemonitorbe.dto.NoteDto;
import che.glucosemonitorbe.dto.NotesSummaryResponse;
import che.glucosemonitorbe.dto.UpdateNoteRequest;
import che.glucosemonitorbe.domain.ActivityIntensity;
import che.glucosemonitorbe.domain.ActivityType;
import che.glucosemonitorbe.domain.InjectionSiteZone;
import che.glucosemonitorbe.entity.Note;
import che.glucosemonitorbe.exception.ResourceNotFoundException;
import che.glucosemonitorbe.mapper.NoteMapper;
import che.glucosemonitorbe.repository.NoteRepository;
import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import che.glucosemonitorbe.service.observer.GlucoseAlertService;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.ApplicationEventPublisher;
import che.glucosemonitorbe.domain.NoteDeleted;
import che.glucosemonitorbe.domain.NoteLogged;
import che.glucosemonitorbe.domain.RapidInsulinLogged;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Objects;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@Transactional
@RequiredArgsConstructor
public class NotesService {

    private final NoteRepository noteRepository;
    private final NoteMapper noteMapper;
    private final FoodCompositionService foodCompositionService;
    private final ObjectMapper objectMapper;
    private final GlucoseAlertService glucoseAlertService;
    private final UserService userService;
    private final NotePhotoStorageService notePhotoStorageService;
    private final ForecastSnapshotTrigger forecastSnapshotTrigger;
    private final ApplicationEventPublisher eventPublisher;
    private final UserInsulinPreferencesService userInsulinPreferencesService;
    
    /**
     * Get all notes for a user.
     * P5 fix: @Cacheable avoids repeated full-table scans on every iOS poll (every 30 s).
     * Cache is evicted by createNote / updateNote / deleteNote below.
     */
    @Cacheable(value = "userNotes", key = "#userId")
    public List<NoteDto> getAllNotes(UUID userId) {
        List<Note> notes = noteRepository.findByUserIdOrderByTimestampDesc(userId);
        return notes.stream()
                .map(this::toDtoWithPhoto)
                .collect(Collectors.toList());
    }
    
    /**
     * Get notes within a date range for a user
     */
    public List<NoteDto> getNotesInRange(UUID userId, LocalDateTime startDate, LocalDateTime endDate) {
        List<Note> notes = noteRepository.findByUserIdAndTimestampBetween(userId, startDate, endDate);
        return notes.stream()
                .map(this::toDtoWithPhoto)
                .collect(Collectors.toList());
    }
    
    /**
     * Get a specific note by ID for a user
     */
    public NoteDto getNoteById(UUID userId, UUID noteId) {
        Note note = noteRepository.findByIdAndUserId(noteId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Note not found: " + noteId));
        return toDtoWithPhoto(note);
    }
    
    /**
     * Create a new note for a user
     */
    @CacheEvict(value = "userNotes", key = "#userId")
    public NoteDto createNote(UUID userId, CreateNoteRequest request) {
        Note note = new Note(
            userId,
            request.getTimestamp(),
            request.getCarbs(),
            request.getInsulin() != null ? request.getInsulin() : 0.0,
            request.getMeal(),
            request.getComment(),
            request.getGlucoseValue(),
            request.getDetailedInput(),
            request.getInsulinDose()
        );
        note.setType(request.getType() != null ? request.getType() : Note.TYPE_NORMAL);
        note.setChatMessageId(request.getChatMessageId());
        note.setCarbsLow(request.getCarbsLow());
        note.setCarbsHigh(request.getCarbsHigh());
        note.setContextTags(request.getContextTags());
        applyActivityFields(note, request.getActivityType(), request.getIntensity(), request.getDurationMin());
        applySiteZone(note, request.getSiteZone());
        // Record which insulin this dose is. Stamped once, here: a later change of the user's
        // preference must not re-label doses already taken.
        note.setInsulinCode(userInsulinPreferencesService.currentCodeFor(userId, note));
        note.setMockData(Boolean.TRUE.equals(request.getMockData()));
        if (request.getAbsorptionMode() != null) {
            note.setAbsorptionMode(request.getAbsorptionMode());
        }
        // If the client already has a fully-computed nutrition profile (e.g. from the
        // iOS Nutrition analyser), store it directly and skip server-side re-enrichment.
        // This preserves suggestedDurationHours, patternName, bolusStrategy, etc. so
        // the prediction pipeline can produce the correct 4h or 8h forecast.
        if (request.getNutritionProfile() != null && !request.getNutritionProfile().isBlank()) {
            note.setNutritionProfile(request.getNutritionProfile());
            // absorptionMode may already be set above; only override from profile if not.
            if (note.getAbsorptionMode() == null || "DEFAULT_DECAY".equals(note.getAbsorptionMode())) {
                try {
                    com.fasterxml.jackson.databind.JsonNode profileNode =
                            objectMapper.readTree(request.getNutritionProfile());
                    String mode = profileNode.path("absorptionMode").asText(null);
                    if (mode != null && !mode.isBlank()) {
                        note.setAbsorptionMode(mode);
                    }
                } catch (Exception ignored) {}
            }
        } else {
            enrichNutrition(note);
        }
        
        Note savedNote = noteRepository.save(note);
        log.info("Note created: id={} userId={} type={} timestamp={} carbs={} insulin={}",
                savedNote.getId(), userId, savedNote.getType(), savedNote.getTimestamp(),
                savedNote.getCarbs(), savedNote.getInsulin());
        // Freeze the forecast after commit; never blocks or fails the save.
        forecastSnapshotTrigger.noteSaved(userId, savedNote.getId());
        // Stacking guard: a PLANNED meal plan priced before this dose must not be Took (same transaction).
        if (RapidInsulinLogged.isRapidDose(savedNote)) {
            eventPublisher.publishEvent(new RapidInsulinLogged(userId, savedNote.getId(), savedNote.getChatMessageId()));
        }
        // A note that already belongs to a chat message is that message. Anything else (Notes tab,
        // a dose or a meal saved on its own) is written into the chat so insulin and carbs stay in sync.
        if (savedNote.getChatMessageId() == null) {
            eventPublisher.publishEvent(new NoteLogged(userId, savedNote.getId(), loggedText(savedNote)));
        }

        // Fire over-injection check asynchronously - does not block the response.
        // Condition: note has insulin AND we have a current glucose reading to anchor the prediction.
        // Long-acting (basal) doses are not boluses, so they never trigger the over-injection alert.
        double insulinUnits = savedNote.getInsulin() != null ? savedNote.getInsulin() : 0.0;
        if (insulinUnits > 0 && !savedNote.isLongActing()) {
            // Resolve the username from the userId for the calculations service
            try {
                String username = userService.getUserById(userId).getUsername();
                glucoseAlertService.checkOverInjection(
                        userId, username, insulinUnits, savedNote.getGlucoseLevel());
            } catch (Exception ignored) {
                // Username lookup failure must never prevent the note from being saved
            }
        }

        return toDtoWithPhoto(savedNote);
    }

    /**
     * Update an existing note for a user
     */
    @CacheEvict(value = "userNotes", key = "#userId")
    public NoteDto updateNote(UUID userId, UUID noteId, UpdateNoteRequest request) {
        Note existingNote = noteRepository.findByIdAndUserId(noteId, userId).orElse(null);
        if (existingNote == null) {
            return null;
        }
        LocalDateTime oldTimestamp = existingNote.getTimestamp();
        Double oldCarbs = existingNote.getCarbs();
        Double oldInsulin = existingNote.getInsulin();
        String oldType = existingNote.getType();

        // Update fields if provided
        if (request.getTimestamp() != null) {
            existingNote.setTimestamp(request.getTimestamp());
        }
        if (request.getCarbs() != null) {
            existingNote.setCarbs(request.getCarbs());
        }
        if (request.getInsulin() != null) {
            existingNote.setInsulin(request.getInsulin());
        }
        if (request.getMeal() != null) {
            existingNote.setMeal(request.getMeal());
        }
        if (request.getComment() != null) {
            existingNote.setComment(request.getComment());
        }
        if (request.getGlucoseValue() != null) {
            existingNote.setGlucoseLevel(request.getGlucoseValue());
        }
        if (request.getDetailedInput() != null) {
            existingNote.setDetailedInput(request.getDetailedInput());
        }
        if (request.getInsulinDose() != null) {
            existingNote.setInsulinDose(request.getInsulinDose());
        }
        if (request.getMockData() != null) {
            existingNote.setMockData(request.getMockData());
        }
        if (request.getAbsorptionMode() != null) {
            existingNote.setAbsorptionMode(request.getAbsorptionMode());
        }
        // Same precedence as createNote: a client-computed profile wins over server-side
        // enrichment. Enriching unconditionally here overwrote it with a snapshot derived only
        // from detailedInput/comment/carbs, so macros typed on the Edit Note screen came back as
        // 0 g and photo-scanned meals lost patternName / suggestedDurationHours on every edit.
        boolean clientProfileSupplied =
                request.getNutritionProfile() != null && !request.getNutritionProfile().isBlank();
        if (clientProfileSupplied) {
            existingNote.setNutritionProfile(request.getNutritionProfile());
        }
        if (request.getActivityType() != null) existingNote.setActivityType(request.getActivityType());
        if (request.getIntensity() != null)    existingNote.setIntensity(request.getIntensity());
        if (request.getDurationMin() != null)   existingNote.setDurationMin(request.getDurationMin());
        if (existingNote.isActivity()) {
            applyActivityFields(existingNote, existingNote.getActivityType(),
                    existingNote.getIntensity(), existingNote.getDurationMin());
        }
        applySiteZone(existingNote, request.getSiteZone());
        // Only enrich a note that has no profile at all - never to replace an existing one.
        if (!clientProfileSupplied
                && (existingNote.getNutritionProfile() == null
                    || existingNote.getNutritionProfile().isBlank())) {
            enrichNutrition(existingNote);
        }

        Note updatedNote = noteRepository.save(existingNote);
        boolean forecastInputsChanged = !Objects.equals(oldTimestamp, updatedNote.getTimestamp())
                || !Objects.equals(oldCarbs, updatedNote.getCarbs())
                || !Objects.equals(oldInsulin, updatedNote.getInsulin())
                || !Objects.equals(oldType, updatedNote.getType());
        if (forecastInputsChanged) {
            // created_at is written by Hibernate on the JVM clock; convert it to an absolute instant.
            forecastSnapshotTrigger.noteUpdated(userId, noteId, updatedNote.getCreatedAt() == null ? null
                    : updatedNote.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant());
        }
        return toDtoWithPhoto(updatedNote);
    }
    
    /**
     * Delete a note for a user.
     * BUG D1 fix: verify the note belongs to the requesting user before deleting.
     * The findByIdAndUserId check ensures we return false - not true - when the note
     * doesn't exist or doesn't belong to this user.
     */
    @CacheEvict(value = "userNotes", key = "#userId")
    public boolean deleteNote(UUID userId, UUID noteId) {
        Note note = noteRepository.findByIdAndUserId(noteId, userId).orElse(null);
        if (note == null) {
            return false;
        }
        try {
            noteRepository.deleteByIdAndUserId(noteId, userId);
        } catch (Exception e) {
            return false;
        }
        forecastSnapshotTrigger.noteDeleted(noteId);
        // The photo is freed by NotePhotoCleanupListener (object + the chat message's reference to it).
        eventPublisher.publishEvent(new NoteDeleted(userId, noteId, note.getChatMessageId(), deletionText(note),
                note.getTimestamp(), note.getPhotoKey()));
        return true;
    }

    /**
     * One English sentence naming this note, sent to the chat model so a later reply treats the entry
     * as gone. Numbers are the note's own; nothing is estimated.
     */
    static String deletionText(Note n) {
        return sentence("Deleted note", n, true);
    }

    /** The same facts as {@link #deletionText}, for a note that was just saved. */
    static String loggedText(Note n) {
        return sentence("Logged note", n, false);
    }

    private static String sentence(String lead, Note n, boolean removal) {
        StringBuilder sb = new StringBuilder(lead);
        if (n.getTimestamp() != null) {
            sb.append(" at ").append(n.getTimestamp().format(DateTimeFormatter.ofPattern("HH:mm")));
        }
        List<String> parts = new ArrayList<>();
        if (n.isLongActing()) parts.add("long-acting insulin");
        else if (n.isActivity()) parts.add("activity");
        else if (n.isHypoTreatment()) parts.add("fast carbs");
        String meal = n.getMeal();
        if (meal != null && !meal.isBlank() && !"none".equalsIgnoreCase(meal)) {
            parts.add("meal " + meal.trim());
        }
        if (n.getCarbs() != null && n.getCarbs() > 0) parts.add("carbs " + fmt(n.getCarbs()) + " g");
        if (n.getInsulin() != null && n.getInsulin() > 0) parts.add("insulin " + fmt(n.getInsulin()) + " U");
        if (n.getGlucoseLevel() != null) parts.add("glucose " + fmt(n.getGlucoseLevel()) + " mmol/L");
        if (n.isActivity()) {
            if (n.getActivityType() != null && !n.getActivityType().isBlank()) parts.add(n.getActivityType().trim());
            if (n.getIntensity() != null && !n.getIntensity().isBlank()) parts.add(n.getIntensity().trim());
            if (n.getDurationMin() != null && n.getDurationMin() > 0) parts.add(n.getDurationMin() + " min");
        }
        String written = ((n.getDetailedInput() == null ? "" : n.getDetailedInput()) + " "
                + (n.getComment() == null ? "" : n.getComment())).trim();
        if (!written.isBlank()) parts.add("text " + written);
        if (parts.isEmpty()) return removal ? sb.append(" removed.").toString() : sb.append('.').toString();
        return sb.append(": ").append(String.join(", ", parts)).append('.').toString();
    }

    private static String fmt(double v) {
        double r = Math.round(v * 10.0) / 10.0;
        return r == Math.rint(r) ? String.valueOf((long) r) : String.valueOf(r);
    }
    
    /**
     * Get notes summary for a user
     */
    public NotesSummaryResponse getNotesSummary(UUID userId) {
        Long totalNotes = noteRepository.countByUserId(userId);
        
        // Get today's date range
        LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
        LocalDateTime endOfDay = startOfDay.plusDays(1);
        
        Double totalCarbsToday = noteRepository.sumCarbsTodayByUserId(userId, startOfDay, endOfDay);
        Double totalInsulinToday = noteRepository.sumInsulinTodayByUserId(userId, startOfDay, endOfDay);
        Double averageGlucose = noteRepository.averageGlucoseTodayByUserId(userId, startOfDay, endOfDay);
        
        // Calculate carb-insulin ratio
        Double carbInsulinRatio = 0.0;
        if (totalInsulinToday != null && totalInsulinToday > 0) {
            carbInsulinRatio = totalCarbsToday / totalInsulinToday;
        }
        
        return new NotesSummaryResponse(
            totalNotes,
            totalCarbsToday != null ? totalCarbsToday : 0.0,
            totalInsulinToday != null ? totalInsulinToday : 0.0,
            averageGlucose,
            carbInsulinRatio
        );
    }
    
    /**
     * Get today's notes for a user
     */
    public List<NoteDto> getTodayNotes(UUID userId) {
        // Get today's date range
        LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
        LocalDateTime endOfDay = startOfDay.plusDays(1);
        
        List<Note> notes = noteRepository.findTodayNotesByUserId(userId, startOfDay, endOfDay);
        return notes.stream()
                .map(this::toDtoWithPhoto)
                .collect(Collectors.toList());
    }
    
    /**
     * Check if a note exists and belongs to the user
     */
    public boolean noteExistsAndBelongsToUser(UUID userId, UUID noteId) {
        return noteRepository.findByIdAndUserId(noteId, userId).isPresent();
    }

    /**
     * Upload a meal photo for an existing note, replacing any previous photo.
     */
    @CacheEvict(value = "userNotes", key = "#userId")
    public NoteDto uploadPhoto(UUID userId, UUID noteId, MultipartFile photo) {
        Note note = noteRepository.findByIdAndUserId(noteId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Note not found: " + noteId));
        String previousKey = note.getPhotoKey();
        String key = notePhotoStorageService.upload(userId, noteId, photo);
        note.setPhotoKey(key);
        Note savedNote = noteRepository.save(note);
        if (previousKey != null && !previousKey.equals(key)) {
            notePhotoStorageService.delete(previousKey);
        }
        return toDtoWithPhoto(savedNote);
    }

    /**
     * Point a note at a photo already in storage under this user's prefix (the assistant chat uploads
     * the meal photo before the note exists). Keys outside {@code notes/{userId}/} are refused, so a
     * note can never be pointed at another user's object.
     */
    @CacheEvict(value = "userNotes", key = "#userId")
    public void attachStoredPhoto(UUID userId, UUID noteId, String photoKey) {
        if (photoKey == null || !photoKey.startsWith("notes/" + userId + "/") || photoKey.contains("..")) {
            throw new IllegalArgumentException("Photo key does not belong to user " + userId);
        }
        Note note = noteRepository.findByIdAndUserId(noteId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Note not found: " + noteId));
        note.setPhotoKey(photoKey);
        noteRepository.save(note);
    }

    /**
     * Fetch the meal photo for a note, streamed from storage via the backend so the
     * object store never needs to be reachable directly from clients.
     */
    public NotePhotoStorageService.PhotoObject getPhoto(UUID userId, UUID noteId) {
        Note note = noteRepository.findByIdAndUserId(noteId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Note not found: " + noteId));
        NotePhotoStorageService.PhotoObject photo = notePhotoStorageService.download(note.getPhotoKey());
        if (photo == null) {
            throw new ResourceNotFoundException("Note has no photo: " + noteId);
        }
        return photo;
    }

    /** Map a note to its DTO, resolving {@code photoKey} to a backend-relative {@code photoUrl}. */
    /** Sane upper bound for a single logged activity's duration [min]. */
    private static final int MAX_ACTIVITY_DURATION_MIN = 24 * 60;

    /**
     * Validate + normalise the activity fields of an activity note (no-op for non-activity notes).
     * Rejects unknown type/intensity or non-positive/oversized duration, and fills the
     * NOT-NULL note columns (carbs/insulin/meal) that an activity note otherwise leaves empty.
     */
    /**
     * Validate + store the injection site of an insulin note (spec F7). {@code null} leaves it unchanged;
     * an unknown code, or a site on a note without insulin, is a 400.
     */
    private void applySiteZone(Note note, String siteZone) {
        if (siteZone == null) return;
        InjectionSiteZone zone = InjectionSiteZone.fromCode(siteZone);
        if (zone == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid site_zone");
        }
        if (note.getInsulin() == null || note.getInsulin() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "site_zone applies only to insulin notes");
        }
        note.setSiteZone(zone.code());
    }

    private void applyActivityFields(Note note, String activityType, String intensity, Integer durationMin) {
        if (!note.isActivity()) return;
        ActivityType type = ActivityType.fromName(activityType);
        ActivityIntensity level = ActivityIntensity.fromName(intensity);
        if (type == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or missing activity_type");
        }
        if (level == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or missing intensity");
        }
        if (durationMin == null || durationMin <= 0 || durationMin > MAX_ACTIVITY_DURATION_MIN) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "duration_min must be between 1 and " + MAX_ACTIVITY_DURATION_MIN);
        }
        note.setActivityType(type.name());
        note.setIntensity(level.name());
        note.setDurationMin(durationMin);
        if (note.getCarbs() == null) note.setCarbs(0.0);
        if (note.getInsulin() == null) note.setInsulin(0.0);
        if (note.getMeal() == null || note.getMeal().isBlank()) note.setMeal(type.name());
    }

    private NoteDto toDtoWithPhoto(Note note) {
        NoteDto dto = noteMapper.toDto(note);
        if (note.getPhotoKey() != null && !note.getPhotoKey().isBlank() && notePhotoStorageService.isEnabled()) {
            dto.setPhotoUrl("/api/notes/" + note.getId() + "/photo");
        }
        return dto;
    }

    private void enrichNutrition(Note note) {
        try {
            NutritionSnapshot snapshot = foodCompositionService.composeFromText(
                    note.getUserId(),
                    note.getDetailedInput(),
                    note.getComment(),
                    note.getCarbs()
            );
            note.setAbsorptionMode(snapshot.getAbsorptionMode());
            note.setNutritionProfile(objectMapper.writeValueAsString(snapshot));
        } catch (Exception ignored) {
            // Preserve client-supplied absorptionMode when enrichment fails; fall back to DEFAULT_DECAY.
            if (note.getAbsorptionMode() == null) {
                note.setAbsorptionMode("DEFAULT_DECAY");
            }
            note.setNutritionProfile(null);
        }
    }
}
