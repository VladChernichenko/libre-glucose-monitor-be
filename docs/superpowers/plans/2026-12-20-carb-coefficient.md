# Carb Coefficient per Meal Window Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the stored per-window carb ratio with a stored per-window carb coefficient (CSF, mmol/L per 10 g) and calculate the ratio as `10 × window ISF ÷ window CSF` everywhere.

**Architecture:** `user_settings` stores `csf_*` instead of `grams_per_unit_*`. `UserSettingsDTO` keeps the ratio API (`getWindowGramsPerUnit`, `getEffectiveGramsPerUnit`, `getEffectiveGramsPerUnitByWindow`) but computes it, so dosing, Hovorka, meal plan and twin are untouched. Carb-rise math and the ISF learner switch to `grams × CSF / 10`. The morning card converts learned ratios to CSF. iOS edits CSF and shows the ratio read-only.

**Tech Stack:** Spring Boot / JPA / Flyway / Postgres (BE, Gradle, JUnit 5); SwiftUI (iOS, XCTest).

**Spec:** `docs/superpowers/specs/2026-12-20-carb-coefficient-design.md`

## Global Constraints

- Ratio formula: `gramsPerUnit = 10 × ISF / CSF`; CSF unit is mmol/L per 10 g.
- CSF valid input range 0.2–10; NULL = no coefficient for that window (no ratio → dosing refused there).
- A calculated window ratio outside 3–30 g/U is "no ratio" (existing refusal / neutral-meal behaviour unchanged).
- Default CSF for new users: 2.0.
- Sick multiplier is applied once, through the effective ISF; CSF itself is never sick-scaled.
- Schema rule: edit `V1__baseline_schema.sql`, no new `ALTER TABLE` migration; existing DBs via `scripts/upgrade-existing-db.sql` + `flyway repair`.
- Migration conversion: `csf_w = round(10 × coalesce(isf_w, isf) / grams_per_unit_w, 2)`, NULL stays NULL.
- Run only the involved test classes (BE: `./gradlew test --tests '<Class>'`); never the full suite.
- UI copy: "Carb coefficient" / "mmol/L per 10 g"; ratio row "Carb ratio" / "grams per unit", read-only.

## Review Focus

- A window with CSF but its ISF override NULL → ratio uses base `isf` (test in Task 1).
- Sick mode active → effective ratio equals old behaviour (base ratio × multiplier), not multiplier² (Task 1).
- Upgrade of a DB where a window ratio is NULL → CSF NULL, dosing still refused there (Task 2).
- Client still sends `gramsPerUnit*` on save (old iPhone build) → ignored, CSF unchanged (Task 1).
- Card proposes both ISF and ratio for one window → CSF converted with the *proposed* ISF, so the accepted ratio equals the proposed ratio (Task 4).

---

### Task 1: CSF storage and calculated ratio (BE)

**Files:**
- Modify: `src/main/resources/db/migration/V1__baseline_schema.sql:49-52,69-72`
- Modify: `src/main/java/che/glucosemonitorbe/entity/UserSettings.java:19-47`
- Modify: `src/main/java/che/glucosemonitorbe/dto/UserSettingsDTO.java:28-38,143-178`
- Modify: `src/main/java/che/glucosemonitorbe/service/UserSettingsService.java:69-76,95-124,150-162,248-253`
- Modify: `src/main/java/che/glucosemonitorbe/service/CarbRatioMealWindowProfileService.java` (only if it reads the removed setters)
- Modify (tests, mechanical): `src/test/java/che/glucosemonitorbe/dto/TestWindowRatios.java` and every test listed by `grep -rl "setGramsPerUnit" src/test`
- Test: `src/test/java/che/glucosemonitorbe/dto/UserSettingsDTOWindowRatioTest.java`, `UserSettingsDTOSickTest.java`, `UserSettingsDTOValidationTest.java`, `service/UserSettingsServiceTest.java`, `service/InsulinCalculatorServiceRatioWindowTest.java`

**Interfaces:**
- Produces (UserSettingsDTO):
  - fields `Double csfBreakfast, csfLunch, csfDinner, csfNight` (`@DecimalMin("0.2") @DecimalMax("10.0")`, NULL on input = leave unchanged)
  - `Double getCsf(MealWindow w)`, `Double getWindowCsf(LocalDateTime time)`
  - `Double getWindowIsf(MealWindow w)` = override ?? `isf`
  - `Double getWindowGramsPerUnit(MealWindow w)` = `10 × getWindowIsf(w) / getCsf(w)`, null if either null or ≤ 0 (signature unchanged)
  - `getEffectiveGramsPerUnit(time)` = `10 × getEffectiveIsf(time) / getWindowCsf(time)` (no extra multiplier)
  - `getEffectiveGramsPerUnitByWindow(time)` likewise per window
  - read-only JSON getters `getGramsPerUnitBreakfast()` … `getGramsPerUnitNight()` returning the calculated window ratio; no setters
  - `void setCsfFromRatio(MealWindow w, Double gramsPerUnit)`: sets CSF = `10 × getWindowIsf(w) / gramsPerUnit` (null → null). Call after ISF is set.
- Produces (UserSettings entity): `csfBreakfast…csfNight` columns `csf_breakfast…csf_night`, `DEFAULT_CSF = 2.0` replacing `DEFAULT_GRAMS_PER_UNIT`.
- Produces (test helper): `TestWindowRatios.setAll(UserSettingsDTO s, Double gramsPerUnit)` now calls `setCsfFromRatio` for each window.

- [ ] **Step 1: Write failing tests in `UserSettingsDTOWindowRatioTest`**

```java
@Test void ratioIsCalculatedFromWindowIsfAndCsf() {
    var s = new UserSettingsDTO(); s.setIsf(1.0); s.setIsfDinner(0.79);
    s.setCsfBreakfast(2.0); s.setCsfDinner(1.13);
    assertEquals(5.0, s.getWindowGramsPerUnit(MealWindow.BREAKFAST), 1e-9);   // base ISF used
    assertEquals(6.99, s.getWindowGramsPerUnit(MealWindow.DINNER), 0.01);
    assertNull(s.getWindowGramsPerUnit(MealWindow.LUNCH));                    // no CSF
}
@Test void setCsfFromRatioRoundTrips() {
    var s = new UserSettingsDTO(); s.setIsf(1.0);
    s.setCsfFromRatio(MealWindow.NIGHT, 8.0);
    assertEquals(1.25, s.getCsfNight(), 1e-9);
    assertEquals(8.0, s.getWindowGramsPerUnit(MealWindow.NIGHT), 1e-9);
}
@Test void jsonExposesCalculatedRatioAndIgnoresItOnInput() throws Exception {
    var om = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    var s = new UserSettingsDTO(); s.setIsf(1.0); s.setCsfLunch(2.0);
    assertEquals(5.0, om.readTree(om.writeValueAsString(s)).get("gramsPerUnitLunch").asDouble(), 1e-9);
    var in = om.readValue("{\"csfLunch\":1.0,\"gramsPerUnitLunch\":20}", UserSettingsDTO.class);
    assertEquals(1.0, in.getCsfLunch());
}
```

In `UserSettingsDTOSickTest` add `sickRatioScalesOnceThroughIsf`: ISF 1.0, CSF 2.0 everywhere, sick multiplier m → `getEffectiveGramsPerUnit(t) == 5.0 × m`.
In `UserSettingsDTOValidationTest` add `csfOutsideRangeIsRejected` for 0.1 and 10.5, accepted for 0.2 and 10.0.
In `InsulinCalculatorServiceRatioWindowTest` add `ratioDerivedOutsideEnvelopeRefusesDosing`: ISF 1.0, CSF 0.3 (ratio 33) → `DosingRefusedException`.
In `UserSettingsServiceTest` add `saveStoresCsfAndIgnoresRatio` and `newUserDefaultsCsfToTwo` (DTO from `loadRaw` for missing row has CSF 2.0 in every window → ratio 5.0).

- [ ] **Step 2: Run and see them fail**

Run: `./gradlew test --tests 'che.glucosemonitorbe.dto.UserSettingsDTO*' --tests 'che.glucosemonitorbe.service.UserSettingsServiceTest' --tests 'che.glucosemonitorbe.service.InsulinCalculatorServiceRatioWindowTest'`
Expected: compilation failure (no `csf*` / `setCsfFromRatio`).

- [ ] **Step 3: Implement**

V1: replace the four `grams_per_unit_*` columns with `csf_* DOUBLE PRECISION` (comment: mmol/L rise per 10 g carbs without insulin; NULL = no ratio, dosing refused) and the four `chk_user_settings_gpu_*` CHECKs with `chk_user_settings_csf_*` (`IS NULL OR (x >= 0.2 AND x <= 10)`). Entity, DTO and `UserSettingsService` (default row, `updateSettings`, `convertToDTO`, log lines) per Interfaces. Fix every test that called `setGramsPerUnit*` to set ISF first, then `setCsfFromRatio`/`TestWindowRatios.setAll` (same ratio values as before, so their assertions hold).

- [ ] **Step 4: Run the Step 2 command plus the mechanically edited tests**

Run: Step 2 command, then `./gradlew compileTestJava` and `--tests` for each test file edited in Step 3.
Expected: PASS.

- [ ] **Step 5: Commit** — `feat(settings): store carb coefficient per window, calculate the carb ratio`

### Task 2: Upgrade existing databases (BE)

**Files:**
- Modify: `scripts/upgrade-existing-db.sql` (append a section after the `chk_user_settings_gpu_*` block; update the header's "Applies to" list with "V28 – main before the carb coefficient")
- Test: `src/test/java/che/glucosemonitorbe/integration/ExistingDbUpgradeIT.java`

**Interfaces:**
- Consumes: Task 1 schema (`csf_*` columns and checks).

- [ ] **Step 1: Write failing test** `mainV28DatabaseConvertsRatiosToCoefficients` in `ExistingDbUpgradeIT`, following `mainV20DatabaseMovesTheSingleRatioIntoTheWindows`: seed a row with `isf=1.0, isf_dinner=0.79, grams_per_unit_breakfast=5, grams_per_unit_dinner=7, grams_per_unit_lunch=NULL`, run the script, assert `csf_breakfast=2.00`, `csf_dinner=1.13`, `csf_lunch IS NULL`, column `grams_per_unit_breakfast` gone, and the app boots (Hibernate validate). Also update the existing V20 tests' final assertions to read `csf_*` (expected = 10 × isf ÷ old expected ratio, rounded 2).

- [ ] **Step 2: Run** `./gradlew test --tests 'che.glucosemonitorbe.integration.ExistingDbUpgradeIT'` — Expected: FAIL.

- [ ] **Step 3: Implement the script section** (idempotent, re-runnable):

```sql
DO $$
BEGIN
  ALTER TABLE user_settings
    ADD COLUMN IF NOT EXISTS csf_breakfast DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS csf_lunch     DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS csf_dinner    DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS csf_night     DOUBLE PRECISION;
  IF EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = current_schema() AND table_name = 'user_settings'
               AND column_name = 'grams_per_unit_breakfast') THEN
    UPDATE user_settings SET
      csf_breakfast = round((10 * coalesce(isf_breakfast, isf) / grams_per_unit_breakfast)::numeric, 2),
      csf_lunch     = round((10 * coalesce(isf_lunch,     isf) / grams_per_unit_lunch)::numeric, 2),
      csf_dinner    = round((10 * coalesce(isf_dinner,    isf) / grams_per_unit_dinner)::numeric, 2),
      csf_night     = round((10 * coalesce(isf_night,     isf) / grams_per_unit_night)::numeric, 2);
    ALTER TABLE user_settings
      DROP COLUMN grams_per_unit_breakfast, DROP COLUMN grams_per_unit_lunch,
      DROP COLUMN grams_per_unit_dinner,    DROP COLUMN grams_per_unit_night;
  END IF;
END $$;
```

Then add the four `chk_user_settings_csf_*` constraints with the existing `IF NOT EXISTS (… pg_constraint …)` pattern. Converted values outside 0.2–10 must not abort the script: clamp them to NULL before adding the checks (log nothing; a NULL window refuses dosing, which the old out-of-range ratio also did).

- [ ] **Step 4: Run** Step 2 command — Expected: PASS.
- [ ] **Step 5: Commit** — `feat(db): convert window carb ratios to carb coefficients on upgrade`

### Task 3: Carb rise and ISF learner use CSF (BE)

**Files:**
- Modify: `src/main/java/che/glucosemonitorbe/service/GlucoseCalculationsService.java:60-72,610-611,660-661`
- Modify: `src/main/java/che/glucosemonitorbe/service/IsfMealWindowProfileService.java:100-101,369-381`
- Modify: `src/main/java/che/glucosemonitorbe/service/CarbsOnBoardService.java:71` (comment only)
- Test: `service/GlucoseCalculationsServiceTest.java`, `service/IsfMealWindowProfileServiceTest.java`

**Interfaces:**
- Consumes: `UserSettingsDTO.getWindowCsf(LocalDateTime)` (Task 1).
- Produces: `static double carbRiseMmol(double grams, Double csf)` = `grams × csf / 10`; 0 when csf null/non-finite or outside 0.2–10 or grams non-finite.

- [ ] **Step 1: Failing tests**
  - `GlucoseCalculationsServiceTest.carbRiseUsesCoefficientOnly`: `carbRiseMmol(30, 2.0) == 6.0`; `carbRiseMmol(30, null) == 0`; `carbRiseMmol(30, 12.0) == 0`.
  - `IsfMealWindowProfileServiceTest.correctionWithSmallSnackUsesCoefficient`: CSF 2.0, absorbed 5 g, 2 U, observed delta −3.0 → learned ISF `(5×0.2 + 3.0)/2 = 2.0`; and the same event with window ISF override changed from 1.0 to 3.0 learns the same 2.0 (no dependence on current ISF).
- [ ] **Step 2: Run** `./gradlew test --tests 'che.glucosemonitorbe.service.GlucoseCalculationsServiceTest' --tests 'che.glucosemonitorbe.service.IsfMealWindowProfileServiceTest'` — FAIL.
- [ ] **Step 3: Implement.** Callers pass `userSettings.getWindowCsf(t)`; the learner computes `isf = (absorbedGrams × csf / 10 − observedDelta) / units`, guarding `|units| < MIN_NET_UNITS` instead of the old denominator, and skipping when CSF is null/out of range; replace `MIN/MAX_GRAMS_PER_UNIT` there with `MIN_CSF = 0.2`, `MAX_CSF = 10.0`.
- [ ] **Step 4: Run** Step 2 command plus `--tests 'che.glucosemonitorbe.service.GlucoseCalculationsDashboardWatchTest'` — PASS (existing expectations hold when CSF = 10 × ISF / old ratio; if an assertion moves, it is because ISF and ratio-ISF differed in that test — fix the fixture, not the formula).
- [ ] **Step 5: Commit** — `feat(model): carb rise and ISF learner use the carb coefficient`

### Task 4: Morning card proposes carb coefficients (BE)

**Files:**
- Modify: `src/main/java/che/glucosemonitorbe/dto/IsfMealWindowSuggestionDTO.java:46-51`
- Modify: `src/main/java/che/glucosemonitorbe/service/IsfMealWindowSuggestionService.java:112-160,172-211`
- Test: `service/IsfMealWindowSuggestionServiceTest.java`, `controller/IsfMealWindowControllerTest.java`

**Interfaces:**
- Consumes: `UserSettingsDTO.setCsfFromRatio`, `getCsf(MealWindow)` (Task 1).
- Produces: `WindowProposal.currentCsf`, `WindowProposal.proposedCsf` (Double, 2 decimals). Existing `currentGramsPerUnit` / `proposedGramsPerUnit` stay for display. `proposedCsf = 10 × (proposedIsf ?? currentIsf) / proposedGramsPerUnit`.

- [ ] **Step 1: Failing tests**
  - `proposalCarriesCoefficient`: current ISF 1.0, CSF 2.0 (ratio 5), learned ratio 5.5 → `proposedGramsPerUnit 5.5`, `proposedCsf 1.82`, `currentCsf 2.0`.
  - `acceptWithRatiosWritesCoefficientAgainstProposedIsf`: window proposes ISF 1.2 and ratio 6.0 → after `accept(userId, true)` the saved CSF is `2.0` and `getWindowGramsPerUnit == 6.0`.
  - `acceptWithoutRatiosKeepsCoefficient`: `accept(userId, false)` with a new ISF leaves CSF unchanged (ratio moves with ISF).
- [ ] **Step 2: Run** `./gradlew test --tests 'che.glucosemonitorbe.service.IsfMealWindowSuggestionServiceTest' --tests 'che.glucosemonitorbe.controller.IsfMealWindowController*'` — FAIL.
- [ ] **Step 3: Implement.** In `accept`, copy current CSFs into the patch, apply proposed ISFs first, then for ratio proposals call `patch.setCsfFromRatio(mw, w.getProposedGramsPerUnit())`. In `buildProposals`, fill `currentCsf` / `proposedCsf`.
- [ ] **Step 4: Run** Step 2 command plus `--tests 'che.glucosemonitorbe.integration.CarbRatioWindowE2ETest'` (update its fixture to CSF) — PASS.
- [ ] **Step 5: Commit** — `feat(card): meal-window card proposes carb coefficients`

### Task 5: iPhone settings and card (iOS repo `glucose-monitor-iphone`)

**Files:**
- Modify: `GlucoseMonitor/BackendAPI.swift:213-243,840-896`
- Modify: `GlucoseMonitor/SettingsView.swift:170-240,315-345`
- Test: `GlucoseMonitorTests/BackendAPIHovorkaTests.swift`

**Interfaces:**
- Consumes: BE JSON `csfBreakfast…csfNight` (read/write), `gramsPerUnitBreakfast…Night` (read-only), card `currentCsf`/`proposedCsf`.
- Produces: `COBSettings.csfBreakfast…csfNight: Double?` (encoded, nil omitted); `gramsPerUnit*` decoded but **not encoded** (custom `CodingKeys`/`encode(to:)`).

- [ ] **Step 1: Failing tests** in `BackendAPIHovorkaTests`:
  - `testCOBSettings_decode_readsCsfAndCalculatedRatio` (JSON with `csfBreakfast: 2.0, gramsPerUnitBreakfast: 5.0`).
  - `testCOBSettings_encode_sendsCsfNotRatio`: encoded JSON has `csfLunch`, has no `gramsPerUnitLunch`; nil CSF omitted.
  - `testWindowProposal_summary_showsCoefficient`: `"currentCsf":2.0,"proposedCsf":1.82` → summary text `"Carb coefficient 2.00 → 1.82"`.
  - Update `testCOBSettings_roundTrip_preservesGramsPerUnit` to round-trip CSF.
- [ ] **Step 2: Run** `xcodebuild test -scheme GlucoseMonitor -project GlucoseMonitor.xcodeproj -destination 'platform=iOS Simulator,name=iPhone 16,OS=18.3.1' -derivedDataPath /tmp/gm-derived -only-testing:GlucoseMonitorTests/BackendAPIHovorkaTests CODE_SIGNING_ALLOWED=NO > /tmp/gm-test.log 2>&1; echo $?` — non-zero.
- [ ] **Step 3: Implement.** Each window section in `SettingsView`: ISF row (unchanged), "Carb coefficient" / "mmol/L per 10 g" editable (step 0.1, range 0.2–10, default 2.0), "Carb ratio" / "grams per unit" read-only, shown as `10 × window ISF ÷ CSF` computed live from the current bindings (window ISF falls back to base ISF), "—" when CSF is nil. Card text uses the coefficient.
- [ ] **Step 4: Run** Step 2 command; expect `0` and `** TEST SUCCEEDED **` in the log.
- [ ] **Step 5: Commit** (iOS repo) — `feat(settings): edit carb coefficient, show carb ratio as calculated`

### Task 6: Dev DB upgrade and end-to-end check

- [ ] **Step 1:** Back up the dev DB (`pg_dump` to the session scratchpad), run `psql -v ON_ERROR_STOP=1 -d <dev db> -f scripts/upgrade-existing-db.sql`, then `./gradlew flywayRepair` (or the repair route used for the carb-ratio change).
- [ ] **Step 2:** Start the BE; `GET /api/user-settings` for the user returns `csf*` and calculated `gramsPerUnit*` equal to the pre-upgrade ratios (compare with the backup).
- [ ] **Step 3:** Run the iPhone app in the simulator, open Settings: each window shows ISF, Carb coefficient, read-only Carb ratio; change dinner coefficient 1.13 → 1.5 and save; ratio row and a calculator dose reflect the new value. Screenshot as proof.
- [ ] **Step 4:** Update memory note `carb-ratio-per-meal-window` (CSF is now stored; ratio calculated) and add prod rollout reminder (script + `flyway repair` before deploy, install new iPhone build after).
