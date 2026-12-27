package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.RegisterRequest;
import che.glucosemonitorbe.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class AuthControllerRegistrationClosedTest {

    @Test
    void closedRegistrationIsForbiddenAndCreatesNoUser() {
        AuthService authService = mock(AuthService.class);
        AuthController controller = new AuthController(authService);
        ReflectionTestUtils.setField(controller, "registrationClosed", true);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller.register(new RegisterRequest()));

        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verifyNoInteractions(authService);
    }
}
