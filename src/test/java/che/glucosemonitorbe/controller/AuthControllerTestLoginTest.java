package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.AuthResponse;
import che.glucosemonitorbe.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthControllerTestLoginTest {

    @Test
    void offByDefaultAndTouchesNothing() {
        AuthService authService = mock(AuthService.class);
        AuthController controller = new AuthController(authService);
        ReflectionTestUtils.setField(controller, "testLoginUsername", "");

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, controller::testLogin);

        assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        verifyNoInteractions(authService);
    }

    @Test
    void whenEnabledSignsInAsTheConfiguredAccountOnly() {
        AuthService authService = mock(AuthService.class);
        AuthResponse tokens = AuthResponse.builder().accessToken("a").refreshToken("r").tokenType("Bearer").build();
        when(authService.loginAsExistingUser("test_diligent")).thenReturn(tokens);
        AuthController controller = new AuthController(authService);
        ReflectionTestUtils.setField(controller, "testLoginUsername", "test_diligent");

        assertEquals(tokens, controller.testLogin().getBody());
        verify(authService).loginAsExistingUser("test_diligent");
    }
}
