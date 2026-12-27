# Per-food factors with noisy portions — plan

**Spec:** docs/superpowers/specs/2026-12-27-food-factor-noise-design.md. Executed inline, TDD.

1. `FoodResponseLearner`: speed-only fit below `MIN_STRENGTH_MEALS = 5` (strength 1.0); strength ridge
   ln sd 0.15 (`q = 1 + 2 ln s`). Tests in `FoodResponseLearnerTest`.
2. `FoodResponseLearner`: when the pair misses the 10 % gate, fit and gate speed alone. Same test class.
3. `MealActionService.eating` passes `plan.carbs.low/high` through `CreateNoteRequest` to the note, only
   when the saved carbs equal the planned ones. Tests in `MealActionServiceTest`.

Review focus: a user-edited carb value must not keep the photo's range; speed-only strength must be
exactly 1.0 after normalization.
