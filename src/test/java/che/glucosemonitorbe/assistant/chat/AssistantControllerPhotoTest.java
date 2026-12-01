package che.glucosemonitorbe.assistant.chat;

import che.glucosemonitorbe.assistant.mealplan.MealActionService;
import che.glucosemonitorbe.assistant.snapshot.HitRateService;
import che.glucosemonitorbe.dto.UserDto;
import che.glucosemonitorbe.service.UserService;
import che.glucosemonitorbe.storage.NotePhotoStorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** GET /api/assistant/messages/{id}/photo: the chat photo, owner only, streamed from photo storage. */
class AssistantControllerPhotoTest {

    private final ChatMessageRepository repository = mock(ChatMessageRepository.class);
    private final NotePhotoStorageService photoStorage = mock(NotePhotoStorageService.class);
    private final UserService userService = mock(UserService.class);
    private final UUID userId = UUID.randomUUID();
    private final UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken("alice", null);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        when(userService.getUserByUsername("alice")).thenReturn(UserDto.builder().id(userId).username("alice").build());
        ChatHistoryService history = new ChatHistoryService(repository, new ObjectMapper());
        AssistantController controller = new AssistantController(mock(AssistantService.class), history, photoStorage,
                userService, mock(HitRateService.class), mock(MealActionService.class), mock(NoteRemovalFlow.class),
                mock(DosePurposeService.class), new ObjectMapper());
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private ChatMessage message(UUID owner, String photoKey) {
        ChatMessage m = new ChatMessage();
        m.setId(UUID.randomUUID());
        m.setUserId(owner);
        m.setRole(ChatMessage.Role.USER);
        m.setPhotoKey(photoKey);
        when(repository.findById(m.getId())).thenReturn(Optional.of(m));
        return m;
    }

    @Test
    void servesTheOwnersChatPhoto() throws Exception {
        String key = "notes/" + userId + "/x/meal.jpg";
        ChatMessage m = message(userId, key);
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, 5};
        when(photoStorage.download(key)).thenReturn(new NotePhotoStorageService.PhotoObject(jpeg, "image/jpeg"));

        mockMvc.perform(get("/api/assistant/messages/{id}/photo", m.getId()).principal(auth))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"))
                .andExpect(content().bytes(jpeg));
    }

    @Test
    void anotherUsersMessageIs404AndNeverReadsStorage() throws Exception {
        ChatMessage m = message(UUID.randomUUID(), "notes/other/x/meal.jpg");

        mockMvc.perform(get("/api/assistant/messages/{id}/photo", m.getId()).principal(auth))
                .andExpect(status().isNotFound());
        verifyNoInteractions(photoStorage);
    }

    @Test
    void messageWithoutPhotoOrMissingObjectIs404() throws Exception {
        ChatMessage noPhoto = message(userId, null);
        mockMvc.perform(get("/api/assistant/messages/{id}/photo", noPhoto.getId()).principal(auth))
                .andExpect(status().isNotFound());

        ChatMessage gone = message(userId, "notes/" + userId + "/x/gone.jpg");
        when(photoStorage.download(gone.getPhotoKey())).thenReturn(null);
        mockMvc.perform(get("/api/assistant/messages/{id}/photo", gone.getId()).principal(auth))
                .andExpect(status().isNotFound());
    }
}
