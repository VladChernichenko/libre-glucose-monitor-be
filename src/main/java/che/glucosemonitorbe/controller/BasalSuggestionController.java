package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.basal.BasalSuggestionService;
import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.dto.BasalSuggestionDTO;
import che.glucosemonitorbe.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.function.Consumer;

/** Advice on the long-acting insulin dose. 404 unless twin proposals are enabled. */
@Tag(name = "Basal suggestion", description = "Advice on the long-acting insulin dose from the user's nights")
@RestController
@RequestMapping("/api/basal/suggestion")
@RequiredArgsConstructor
public class BasalSuggestionController {

    private final BasalSuggestionService suggestionService;
    private final FeatureToggleConfig featureToggleConfig;
    private final UserService userService;

    @Operation(summary = "Progress of the basal check and the dose it suggests, if any")
    @GetMapping
    public ResponseEntity<BasalSuggestionDTO> getSuggestion(Authentication auth) {
        requireFeature();
        return ResponseEntity.ok(suggestionService.getSuggestion(userId(auth)));
    }

    @Operation(summary = "Record that the user takes the suggested dose (hides the card for 3 days); 409 if none is shown")
    @PostMapping("/accept")
    public ResponseEntity<Void> accept(Authentication auth) {
        return act(auth, suggestionService::accept);
    }

    @Operation(summary = "Hide the card for 3 days; 409 if it is not shown")
    @PostMapping("/dismiss")
    public ResponseEntity<Void> dismiss(Authentication auth) {
        return act(auth, suggestionService::dismiss);
    }

    private ResponseEntity<Void> act(Authentication auth, Consumer<UUID> action) {
        requireFeature();
        try {
            action.accept(userId(auth));
            return ResponseEntity.ok().build();
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    private void requireFeature() {
        if (!featureToggleConfig.isTwinProposalsEnabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Basal suggestions are not enabled");
        }
    }

    private UUID userId(Authentication auth) {
        return userService.getUserByUsername(auth.getName()).getId();
    }
}
