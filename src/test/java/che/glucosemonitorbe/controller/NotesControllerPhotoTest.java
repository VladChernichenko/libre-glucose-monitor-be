package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.exception.GlobalExceptionHandler;
import che.glucosemonitorbe.exception.ResourceNotFoundException;
import che.glucosemonitorbe.service.NoteNutritionPreparer;
import che.glucosemonitorbe.service.NotesService;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /api/notes/{id}/photo: the authenticated proxy that streams the stored photo back to the app. */
@ExtendWith(MockitoExtension.class)
class NotesControllerPhotoTest {

    @Mock NotesService notesService;
    @Mock UserService userService;
    @Mock NoteNutritionPreparer noteNutritionPreparer;

    private final UUID userId = UUID.randomUUID();
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken("alice", null);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        when(userService.getUserByUsername("alice")).thenReturn(UserDto.builder().id(userId).username("alice").build());
        mockMvc = MockMvcBuilders.standaloneSetup(new NotesController(notesService, userService, noteNutritionPreparer))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void servesTheStoredBytesWithTheirContentType() throws Exception {
        UUID noteId = UUID.randomUUID();
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 1, 2};
        when(notesService.getPhoto(userId, noteId)).thenReturn(new NotePhotoStorageService.PhotoObject(jpeg, "image/jpeg"));

        mockMvc.perform(get("/api/notes/{id}/photo", noteId).principal(auth))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"))
                .andExpect(content().bytes(jpeg));
    }

    @Test
    void unknownContentTypeIsServedAsOctetStream() throws Exception {
        UUID noteId = UUID.randomUUID();
        when(notesService.getPhoto(userId, noteId)).thenReturn(new NotePhotoStorageService.PhotoObject(new byte[]{1}, null));

        mockMvc.perform(get("/api/notes/{id}/photo", noteId).principal(auth))
                .andExpect(status().isOk())
                .andExpect(content().contentType("application/octet-stream"));
    }

    @Test
    void noteWithoutPhotoOrOfAnotherUserIs404() throws Exception {
        UUID noteId = UUID.randomUUID();
        when(notesService.getPhoto(userId, noteId)).thenThrow(new ResourceNotFoundException("Note has no photo"));

        mockMvc.perform(get("/api/notes/{id}/photo", noteId).principal(auth))
                .andExpect(status().isNotFound());
    }
}
