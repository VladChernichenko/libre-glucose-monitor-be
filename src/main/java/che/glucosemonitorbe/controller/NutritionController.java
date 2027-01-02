package che.glucosemonitorbe.controller;

import che.glucosemonitorbe.dto.NutritionAnalyzeRequest;
import che.glucosemonitorbe.service.nutrition.FoodCompositionService;
import che.glucosemonitorbe.service.nutrition.NutritionSnapshot;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Typed foods in, catalog snapshot out. Meal photos are recognised on the note and chat paths
 * (MealNutritionResolver), not here.
 */
@Tag(name = "Nutrition", description = "Catalog nutrition for typed foods")
@Slf4j
@RestController
@RequestMapping("/api/nutrition")
@RequiredArgsConstructor
public class NutritionController {

    private final FoodCompositionService composition;

    @Operation(summary = "Look up typed foods in the catalog and return carbohydrates, fat, protein, fiber, GI and GL")
    @ApiResponses({ @ApiResponse(responseCode = "200", description = "Nutrition snapshot returned"),
            @ApiResponse(responseCode = "400", description = "Ingredients text is blank"),
            @ApiResponse(responseCode = "401", description = "Unauthorized") })
    @PostMapping("/analyze")
    public ResponseEntity<NutritionSnapshot> analyzeIngredients(
            @RequestBody NutritionAnalyzeRequest request,
            Authentication authentication
    ) {
        if (authentication == null || authentication.getName() == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        String ingredients = request.getIngredientsText() == null ? "" : request.getIngredientsText().trim();
        if (ingredients.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        NutritionSnapshot snapshot = composition.composeFromText(ingredients, "", request.getFallbackCarbs());
        log.info("Nutrition analyze user={} source={} carbs={} gi={}",
                authentication.getName(), snapshot.getSource(), snapshot.getTotalCarbs(), snapshot.getEstimatedGi());
        return ResponseEntity.ok(snapshot);
    }
}
