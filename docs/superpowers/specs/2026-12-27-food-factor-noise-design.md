# Per-food factors with noisy portion estimates

## Intent
Portion size read from a photo is the noisiest input, and the user gives only photos. Take from the CGM
what survives that noise (timing, i.e. the personal GI) and be slow about what does not (amplitude).

Terms: `speed` is how fast a food raises this user's glucose; `strength` is how much higher or lower
than its carbs predict. Strength also absorbs the camera's constant error for that food.

## Already in place (unchanged)
- Insulin sensitivity is fitted on correction anchors only; a person-wide meal scale takes the camera's
  constant error across all foods.
- Per-food speed and strength, ridge toward 1.0, leave-one-meal-out gate (10 % better than catalog).
- Clean-meal filter (bolus, no other carbs -60/+180 min, no activity, CGM coverage).

## Changes
1. Strength gets half the ridge sd of speed (ln 0.15 vs 0.3) and needs 5 clean meals; speed needs 3.
2. Gates are separate: speed and strength together when the pair beats the catalog by 10 %; otherwise
   speed alone (strength 1.0) when that beats it by 10 %; otherwise neutral.
3. A meal note keeps the plan's carb range (`carbs_low`, `carbs_high`).

## Approaches considered
- Shape only (speed): safe, but never fixes a food's repeatable amplitude error.
- Speed plus damped strength (chosen).
- Re-estimating the portion from the first 30-60 min of CGM: later; does not help the first dose.

## Non-goals
Weighting meals by their range (no ranges are stored yet), loosening the clean-meal filter, asking the
user for weights.
