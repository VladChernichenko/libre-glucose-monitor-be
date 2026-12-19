# Carb coefficient per meal window — design

Date: 2026-12-20. Status: approved approach (A), design awaiting approval.

## Intent

ISF and carb ratio both depend on insulin. The carb ratio is really two things mixed together: how hard
insulin hits (ISF) and how hard carbs hit. Add the second one as its own setting, the **carb
coefficient (CSF)**: how many mmol/L glucose rises from **10 g of carbs with no insulin**. The carb ratio
stops being an input and is calculated:

```
carb ratio [g/U] = 10 × ISF [mmol/L per U] ÷ CSF [mmol/L per 10 g]
```

So when ISF changes (by hand, by the morning card, by sick mode), the dosing ratio follows on its own,
and a mismatch between windows becomes visible (today: breakfast 1.0 / 5 → 2.0 per 10 g; dinner
0.79 / 7 → 1.1 per 10 g).

## Decisions (user's)

- **Per meal window**: breakfast, lunch, dinner, night each get a CSF, next to that window's ISF.
- **Ratio is calculated only**: shown read-only; nobody types it any more.
- **Approach A**: CSF is stored; the ratio is calculated on the backend; the stored ratio columns go.

## Approaches considered

- **A. Store CSF, calculate the ratio on the backend (chosen).** One source of truth; every ratio
  consumer keeps working through the existing DTO helpers.
- B. Store both, recalculate the ratio on save. Rejected: anything that writes ISF (morning card, ISF
  learner) would leave the stored ratio stale.
- C. Calculate in the phone app. Rejected: the backend doses and forecasts, so it needs the ratio itself.

## Goals / non-goals / anti-goals

- Goal: CSF per window is the input; ratio = 10 × window ISF ÷ window CSF everywhere the ratio is used.
- Goal: **no dose changes on the day this ships** — migrated CSF reproduces today's ratios.
- Non-goal: a single daily CSF; changing the meal windows; changing how the ratio learner learns.
- Anti-goal: any place that still reads a stored ratio, or a sick-mode multiplier applied twice.

## Design

### Database (BE)

Per the repo's schema rules (no `ALTER TABLE` in new migrations; edit the owning file):

- `V1__baseline_schema.sql`: replace `user_settings.grams_per_unit_breakfast|lunch|dinner|night` with
  `csf_breakfast|lunch|dinner|night` (nullable double, mmol/L per 10 g, default 2.0).
- Existing DBs (dev, prod) are converted by `scripts/upgrade-existing-db.sql`: add the `csf_*` columns,
  fill `csf_w = round(10 × coalesce(isf_w, isf) / grams_per_unit_w, 2)` where `grams_per_unit_w` is not
  null (NULL stays NULL), drop the `grams_per_unit_*` columns; then `flyway repair` for the V1 checksum.
  Prod rollout order as for the carb-ratio change: pause deploy, pg_dump, script, flyway repair,
  deploy, resume.
- `carb_ratio_meal_window_snapshots` (learner output, g/U) is unchanged.

### Backend

- `UserSettings` / `UserSettingsDTO`: replace the four `gramsPerUnit*` fields with `csf*` fields.
  Valid input range 0.2–10 mmol/L per 10 g; NULL = no coefficient for that window.
- Default for new users: CSF = 10 × default ISF (1.0) ÷ default ratio (5.0) = 2.0.
- `getWindowGramsPerUnit(window)` becomes `10 × windowIsf(window) ÷ csf(window)`; null when either is
  missing. `getEffectiveGramsPerUnit(time)` = `10 × getEffectiveIsf(time) ÷ csf` — the sick multiplier
  comes in once, through the effective ISF (drop the separate multiplication). Same for
  `getEffectiveGramsPerUnitByWindow`.
- A calculated ratio outside 3–30 g/U counts as "no ratio", exactly as today: the calculator refuses
  to dose for that window and the forecast uses the neutral meal magnitude.
- API: settings GET returns the CSF fields **and** the calculated `gramsPerUnit*` values as read-only;
  `gramsPerUnit*` sent on save are ignored.
- **ISF learner** (`IsfMealWindowProfileService`): its meal-effect term `absorbedGrams / gramsPerUnit × isf`
  becomes `absorbedGrams × csf / 10`, so the learned ISF no longer depends on the current ISF through
  the ratio: `isf = (absorbedGrams × csf / 10 − observedDelta) / units`. Same for
  `GlucoseCalculationsService.carbRiseMmol` (carb rise = grams × CSF / 10).
- **Morning card**: the ratio learner still learns g/U. The card converts it to a proposed CSF =
  10 × window ISF ÷ learned ratio (using the proposed ISF if the card proposes one for that window,
  else the current one), step-capped like today, and "accept with ratios" writes CSF. The DTO gets
  `currentCsf` / `proposedCsf`; the g/U fields stay for display.

### iPhone

- Each window section: **ISF** (editable), **Carb coefficient — mmol/L per 10 g** (editable),
  **Carb ratio — grams per unit** (greyed, read-only). The phone shows the ratio live from the two
  values as the user types (display only); the server value is authoritative after save.
- Morning card shows the coefficient change; wording "carb coefficient" instead of "carb ratio".

## Builder's calls (marked as mine, correct if wrong)

- CSF range 0.2–10 and 2 decimals in storage.
- Live ratio preview on the phone.
- ISF-learner and carb-rise formula rewrites above (they follow from the ratio no longer being independent).
- Card converts learned ratios with the proposed ISF when one is proposed.

## Tests

Focused only: settings DTO/migration round-trip (old ratio → CSF → same ratio), calculator dose at
each window unchanged after migration, sick mode multiplier applied once, ISF learner formula, card
conversion, `CarbRatioWindowE2ETest` and `ExistingDbUpgradeIT` updated; iOS settings binding tests.
