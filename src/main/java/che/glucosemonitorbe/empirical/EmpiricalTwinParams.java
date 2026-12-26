package che.glucosemonitorbe.empirical;

import che.glucosemonitorbe.domain.MealWindow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Parameters of the empirical twin (model v2.4). Units are the model's own: mg/dL, grams,
 * insulin units, minutes. {@link #defaults()} mirrors {@code specs/twin-port/params.json}, which
 * also records the provenance and evidence behind each value.
 *
 * <p>These were tuned by hand on ~5 days of one person's data: a starting point, not population
 * values. A live forecast must use {@link #forUser}, which takes the dosing parameters from the
 * user's settings.</p>
 *
 * @param isf          insulin sensitivity [mg/dL per U]
 * @param crBreakfast  carb ratio for meals logged 05:00-11:00 local [g per U]
 * @param crLunch      carb ratio for meals logged 11:00-16:00 local [g per U]
 * @param crDinner     carb ratio for meals logged 16:00-22:00 local [g per U]
 * @param crNight      carb ratio for meals logged 22:00-05:00 local [g per U]
 * @param csf          fast-sugar rise [mg/dL per g]
 * @param dia          rapid-insulin duration of action [min]
 * @param peak         rapid-insulin activity peak [min]
 * @param kMeal        meal absorption, time to peak [min]
 * @param kFast        fast-sugar absorption, time to peak [min]
 * @param kFruit       fruit absorption, time to peak [min]
 * @param giPow        glycemic-index speed exponent: absorption time x (ref / GI)^giPow; 0 = off
 * @param giMag        glycemic-index size exponent: carbs x (GI / ref)^giMag; 0 = off
 * @param oneU         fraction of a dose of at most 1 U that is actually delivered
 * @param kSlow        fatty-meal slow share, time to peak [min]
 * @param fatSlow      fraction of a fatty meal's carbs that arrive on the slow curve
 * @param walkBoost    insulin-effect multiplier during a walk; 1 = off
 * @param walkDrop     direct glucose use while walking [mg/dL per hour]
 * @param walkDropTail linear fade of the direct glucose use after a walk ends [h]
 * @param walkTail     linear fade of the insulin boost after a walk ends [h]
 * @param alcDrop      glucose drop per drink, spread over the window {@code alcDelayH} and
 *                     {@code alcSpreadH} set [mg/dL per drink]
 * @param drift        background drift [mg/dL per h]
 * @param trendDecayMin fade-out of the carried CGM trend deviation [min]; 0 = off (the v2.4
 *                      reference). A live forecast uses {@link #LIVE_TREND_DECAY_MIN}.
 * @param walkLateDrop glucose use in the late post-exercise window [mg/dL per hour of that window];
 *                     0 = off (the v2.4 reference). A live forecast uses {@link #LIVE_WALK_LATE_DROP}.
 * @param alcDelayH    hours after a drink before its effect starts; 2 in the v2.4 reference, which a
 *                     live forecast moves to {@link #LIVE_ALC_DELAY_H}
 * @param alcSpreadH   hours the effect of a drink is spread over once it starts; 8 in the v2.4
 *                     reference, which a live forecast narrows to {@link #LIVE_ALC_SPREAD_H}
 * @param fatCarbEquiv glucose a fatty meal carries beyond its carbs [g carb-equivalent per g fat],
 *                     absorbed on the slow curve; 0 = off (the v2.4 reference). A live forecast uses
 *                     {@link #LIVE_FAT_CARB_EQUIV}
 * @param driftDawn    extra background drift during the dawn window [mg/dL per h], on top of
 *                     {@code drift}; 0 = off, and it stays off until it is fitted for the user,
 *                     because diurnal insulin sensitivity does not extrapolate from a population
 */
public record EmpiricalTwinParams(
        double isf,
        double crBreakfast,
        double crLunch,
        double crDinner,
        double crNight,
        double csf,
        double dia,
        double peak,
        double kMeal,
        double kFast,
        double kFruit,
        double giPow,
        double giMag,
        double oneU,
        double kSlow,
        double fatSlow,
        double walkBoost,
        double walkDrop,
        double walkDropTail,
        double walkTail,
        double alcDrop,
        double drift,
        double trendDecayMin,
        double walkLateDrop,
        double alcDelayH,
        double alcSpreadH,
        double fatCarbEquiv,
        double driftDawn,
        double carbSizeMag,
        double carbSizeSlow,
        double alcScale
) {
    /**
     * Fade-out of the carried CGM trend deviation used by a live forecast [min]: the deviation
     * enters at full weight at the anchor and falls linearly to 0 at 60 min.
     *
     * <p>Short-horizon forecast accuracy is dominated by the current rate of change, which is why
     * naive trend extrapolation is the baseline glucose-prediction models are measured against
     * (Mosquera-Lopez &amp; Jacobs, J Diabetes Sci Technol 2022, doi:10.1177/19322968211042621);
     * beyond an hour the logged events carry the forecast. The Hovorka path fades its own
     * deviation over 120 min ({@code CgmDeviationModel.DEFAULT_DECAY_MIN}), fitted on replayed
     * forecasts; 60 min is the cautious starting point here until the same replay has been run for
     * this engine.</p>
     */
    public static final double LIVE_TREND_DECAY_MIN = 60;

    /**
     * Glucose use in the late post-exercise window used by a live forecast [mg/dL per hour], for a
     * session of {@link EmpiricalTwinEngine#WALK_LATE_REFERENCE_MIN} minutes.
     *
     * <p>Derived, not fitted. Taplin et al., <i>J Pediatr</i> 2010
     * (doi:10.1016/j.jpeds.2010.06.004) randomised 16 youth after 60 min of exercise: with no
     * treatment the overnight glucose nadir was 127 mg/dL, and with a 20% basal reduction for 6 h
     * it was 172 mg/dL - so the late effect that the reduction was offsetting is worth about
     * 45 mg/dL. Spread over the 4 h window McMahon et al. identified (doi:10.1210/jc.2006-2263)
     * that is about 11 mg/dL per hour; 10 is the round number below it, and it sits at half the
     * during-walk {@code walkDrop} of 20, which matches the late phase being the smaller of the
     * two. Taplin studied children on pumps, so re-fit this on replayed forecasts before trusting
     * the figure.</p>
     */
    public static final double LIVE_WALK_LATE_DROP = 10;

    /**
     * Hours after a drink before its effect starts, used by a live forecast.
     *
     * <p>The v2.4 value of 2 h was fitted on one drink on one evening. Turner et al.,
     * <i>Diabetes Care</i> 2001 (doi:10.2337/diacare.24.11.1888) admitted six men with type 1
     * diabetes and gave them 0.75 g/kg of wine at 21:00 over 90 min, or mineral water, with
     * standardised meals and a basal infusion: there was <b>no significant difference in evening or
     * overnight glucose</b>. The difference appeared the next morning. Fasting glucose at 08:00
     * (+11 h) was lower, the peak after breakfast was 8.9 against 15 mmol/L, and from 10:00 (+13 h)
     * five of the six needed treatment for hypoglycaemia, with nadirs of 1.9 to 2.9 mmol/L. So the
     * effect is placed from +11 h, where the study first measured it.</p>
     */
    public static final double LIVE_ALC_DELAY_H = 11;

    /**
     * Hours a drink's effect is spread over once it starts, used by a live forecast. Turner's study
     * ran to 12:00 noon, +15 h after the drink, with subjects still being treated for
     * hypoglycaemia - so 4 h is where the measuring stopped, not where the effect did.
     */
    public static final double LIVE_ALC_SPREAD_H = 4;

    /**
     * What a live forecast multiplies {@link #alcDrop} by [fraction]: the per-drink fall is halved.
     *
     * <p>{@code params.json} fitted 40 mg/dL per drink on one lager on one evening, and until a
     * tagged note was read onto the model nothing exercised it. Once it ran, a drink tagged at 22:30
     * took the next morning's forecast from 7.0 to 4.78 mmol/L by 13:30: the whole 40 mg/dL,
     * arriving over the 4 h live window instead of the reference's 8 h. This halves the magnitude
     * and leaves the window alone, because the window is where the one controlled study put the
     * effect (Turner et al., <i>Diabetes Care</i> 2001, doi:10.2337/diacare.24.11.1888) while the
     * size rests on that single evening. Set it back to 1 to restore the fitted figure.</p>
     */
    public static final double LIVE_ALC_SCALE = 0.5;

    /**
     * Insulin-effect multiplier while walking, used by a live forecast.
     *
     * <p>The v2.4 value of 1 switches the boost off. {@code params.json} records why: fitted at 1.0
     * because, once fatty-meal timing was modelled, the one logged walk showed no extra insulin
     * effect the data could separate - and that studies usually show 1.2 to 1.5x during moderate
     * walking, to be set once a walk without a fatty meal is logged.</p>
     *
     * <p>1.2 is the bottom of that range. It matters because it is the term that scales with insulin
     * on board, which is what makes a walk after a meal lower glucose far more than the same walk
     * fasted: Helleputte et al., <i>J Clin Endocrinol Metab</i> 2024 (doi:10.1210/clinem/dgae079)
     * measured a fall of 45 +/- 24 mg/dL over 30 min of walking an hour after a standardised meal,
     * against 20 mg/dL per hour of insulin-independent use in this model. {@code walkDrop} is
     * deliberately left alone: the same file records that 40 mg/dL per hour and above made this
     * user's own forecasts worse over 43 anchors, so the rest of that gap wants a refit with the
     * boost on rather than another guess.</p>
     */
    public static final double LIVE_WALK_BOOST = 1.2;

    /**
     * Glucose a fatty meal carries beyond its carbs, used by a live forecast
     * [g carb-equivalent per g fat].
     *
     * <p>The v2.4 model treats fat as a delay only: a fatty meal sends 30% of its carbs onto the
     * 90-minute curve and its total rise is unchanged, so the forecast's area under the curve for a
     * pizza equals that of a lean meal with the same carbs. Across seven studies the predominant
     * effect of dietary fat was late postprandial hyperglycaemia, and high-fat meals needed more
     * insulin than lower-fat meals of identical carbohydrate (Bell et al., <i>Diabetes Care</i> 2015,
     * doi:10.2337/dc15-0100); eleven publications on high-fat meals all found a dual-wave bolus
     * superior, with the additional insulin improving postprandial glycaemia (Metwally et al.,
     * <i>Diabetes Res Clin Pract</i> 2021, doi:10.1016/j.diabres.2020.108516); a fat-protein meal was
     * still raising glucose at 4 to 6 h (Pankowska et al., <i>Diabetes Technol Ther</i> 2012,
     * doi:10.1089/dia.2011.0083).</p>
     *
     * <p>The Warsaw protocol counts 100 kcal of fat and protein as 10 g of carb equivalent, which at
     * 9 kcal per gram of fat is 0.9 g per gram. 0.2 is well under a quarter of that, because
     * {@code params.json} records that adding fat kcal in full overshot this user's forecasts by
     * 1.1 mmol/L. The extra arrives entirely on the slow curve, which is where the late
     * hyperglycaemia sits and may be part of why the earlier attempt overshot. Refit it before
     * trusting the figure.</p>
     */
    public static final double LIVE_FAT_CARB_EQUIV = 0.2;


    /** The v2.4 values of {@code params.json}. */
    public static EmpiricalTwinParams defaults() {
        return new EmpiricalTwinParams(
                27, 7, 10, 10, 10, 3.1,
                240, 55,
                35, 12, 18,
                0.5, 0, 1,
                90, 0.3,
                1, 20, 1, 3,
                40, 0,
                0, 0,
                2, 8,
                0, 0,
                0, 0,
                1);
    }

    /** These parameters with the CGM trend deviation carried and faded over {@code decayMin} min. */
    public EmpiricalTwinParams withTrendDecayMin(double decayMin) {
        return withLiveTerms(Double.isFinite(decayMin) && decayMin > 0 ? decayMin : 0, walkLateDrop,
                alcDelayH, alcSpreadH);
    }

    /** These parameters with {@code dropPerHour} of glucose use in the late post-exercise window. */
    public EmpiricalTwinParams withWalkLateDrop(double dropPerHour) {
        return withLiveTerms(trendDecayMin, Double.isFinite(dropPerHour) && dropPerHour > 0 ? dropPerHour : 0,
                alcDelayH, alcSpreadH);
    }

    /**
     * These parameters with a drink's effect placed {@code delayHours} after it and spread over
     * {@code spreadHours}, in place of the v2.4 window of 2 to 10 h. An unusable value for either
     * keeps the one in force.
     */
    public EmpiricalTwinParams withAlcoholWindow(double delayHours, double spreadHours) {
        return withLiveTerms(trendDecayMin, walkLateDrop,
                Double.isFinite(delayHours) && delayHours >= 0 ? delayHours : alcDelayH,
                Double.isFinite(spreadHours) && spreadHours > 0 ? spreadHours : alcSpreadH);
    }

    /**
     * These parameters with insulin acting {@code boost} times as strongly while walking, fading
     * over {@code walkTail} afterwards. A value below 1 would have walking weaken insulin, which no
     * evidence supports, so anything unusable keeps the multiplier in force.
     */
    public EmpiricalTwinParams withWalkBoost(double boost) {
        return withLiveTerms(trendDecayMin, walkLateDrop, alcDelayH, alcSpreadH,
                Double.isFinite(boost) && boost >= 1 ? boost : walkBoost);
    }

    /**
     * These parameters with {@code mgdlPerHour} of extra background drift during the dawn window,
     * on top of {@code drift}. An unusable value keeps the one in force; a negative one is allowed,
     * since the reverse-dawn hours are a fall rather than a rise.
     *
     * <p>There is deliberately no population default to pass here. Basal insulin need follows a
     * clear diurnal pattern across 4193 days of closed-loop data, high between 00:00 and 10:00 and
     * low between 10:00 and 00:00 (Karakus et al., <i>J Diabetes Sci Technol</i> 2024,
     * doi:10.1177/19322968221106194), but diurnal insulin action in type 1 diabetes is
     * individual-specific and cannot be extrapolated from a population pattern (Hinshaw et al.,
     * <i>Diabetes</i> 2013, doi:10.2337/db12-1759). So the window is the model's and the size of the
     * rise is the user's, fitted from their own fasting nights.</p>
     */
    public EmpiricalTwinParams withDriftDawn(double mgdlPerHour) {
        return new EmpiricalTwinParams(
                isf, crBreakfast, crLunch, crDinner, crNight, csf,
                dia, peak,
                kMeal, kFast, kFruit,
                giPow, giMag, oneU,
                kSlow, fatSlow,
                walkBoost, walkDrop, walkDropTail, walkTail,
                alcDrop, drift,
                trendDecayMin, walkLateDrop,
                alcDelayH, alcSpreadH,
                fatCarbEquiv, Double.isFinite(mgdlPerHour) ? mgdlPerHour : driftDawn,
                carbSizeMag, carbSizeSlow, alcScale);
    }

    /**
     * These parameters with a fatty meal carrying {@code gramsPerGramOfFat} of carb equivalent
     * beyond its carbs, on the slow curve. An unusable or negative value keeps the one in force.
     */
    public EmpiricalTwinParams withFatCarbEquiv(double gramsPerGramOfFat) {
        double value = Double.isFinite(gramsPerGramOfFat) && gramsPerGramOfFat >= 0
                ? gramsPerGramOfFat : fatCarbEquiv;
        return new EmpiricalTwinParams(
                isf, crBreakfast, crLunch, crDinner, crNight, csf,
                dia, peak,
                kMeal, kFast, kFruit,
                giPow, giMag, oneU,
                kSlow, fatSlow,
                walkBoost, walkDrop, walkDropTail, walkTail,
                alcDrop, drift,
                trendDecayMin, walkLateDrop,
                alcDelayH, alcSpreadH,
                value, driftDawn,
                carbSizeMag, carbSizeSlow, alcScale);
    }

    private EmpiricalTwinParams withLiveTerms(double newTrendDecayMin, double newWalkLateDrop,
                                              double newAlcDelayH, double newAlcSpreadH) {
        return withLiveTerms(newTrendDecayMin, newWalkLateDrop, newAlcDelayH, newAlcSpreadH, walkBoost);
    }

    /**
     * These parameters with a very large meal's carbs arriving more slowly, its absorption peak
     * stretched by up to {@code fraction} on the ramp from
     * {@code EmpiricalTwinEngine.CARB_LARGE_REF_G} to {@code EmpiricalTwinEngine.CARB_LARGE_G}.
     * An unusable or negative value keeps the one in force; 0 restores the v2.4 timing.
     *
     * <p>In the trial behind {@code EmpiricalTwinEngine.CARB_SMALL_G}, the 150 g breakfast's
     * excursion pattern differed from every smaller meal: its lowest excursion was 0 to 2 h and its
     * highest 3.5 to 5 h (Cordon et al., <i>Diabet Med</i> 2022, doi:10.1111/dme.14675). A
     * 35-minute absorption peak cannot make that shape, which is why this parameter exists.</p>
     *
     * <p><strong>It cannot be used on its own.</strong> With a 150 g meal dosed at this user's
     * breakfast ratio, stretching the peak by half takes the forecast to 2.66 mmol/L and doubling
     * it to below zero, because the delay leaves a 21 U dose unopposed; the trial's 150 g arm had
     * the second-lowest rate of hypoglycaemia of its four. Raising {@link #carbSizeMag} alongside
     * it does not rescue the shape either: at a stretch of half and a magnitude of 0.2 the forecast
     * is still climbing at 7 h. Reproducing that curve needs the meal's insulin spread out too,
     * which is a dosing change and the remedy the paper itself proposes, so fit the two
     * coefficients together against real meals of this size and not from the paper.</p>
     *
     * <p>Only the main curve is stretched. A fatty meal's slow share is governed by
     * {@link #kSlow}, which is about the fat rather than the size, and liquid sugar is left
     * alone: the trial used solid breakfasts.</p>
     */
    public EmpiricalTwinParams withCarbSizeSlow(double fraction) {
        double value = Double.isFinite(fraction) && fraction >= 0 ? fraction : carbSizeSlow;
        return new EmpiricalTwinParams(
                isf, crBreakfast, crLunch, crDinner, crNight, csf,
                dia, peak,
                kMeal, kFast, kFruit,
                giPow, giMag, oneU,
                kSlow, fatSlow,
                walkBoost, walkDrop, walkDropTail, walkTail,
                alcDrop, drift,
                trendDecayMin, walkLateDrop,
                alcDelayH, alcSpreadH,
                fatCarbEquiv, driftDawn,
                carbSizeMag, value, alcScale);
    }

    /**
     * These parameters with the smallest and largest meals raising glucose by up to
     * {@code fraction} more per gram than the middle of the range. An unusable or negative value
     * keeps the one in force; 0 keeps the carb term linear in quantity.
     *
     * <p>There is deliberately no population value to pass here, only the shape. The trial that
     * found the non-linearity reported which meal sizes needed a stronger ratio, not by how much
     * (Cordon et al., <i>Diabet Med</i> 2022, doi:10.1111/dme.14675), and a figure invented here
     * would move suggested doses for this user's smallest snacks. Fit it from his own anchors: group
     * them into 20 g and under, 50 to 100 g, and 150 g and over, and read off how much the forecast
     * under-reads at the two ends relative to the middle.</p>
     */
    public EmpiricalTwinParams withCarbSizeMag(double fraction) {
        double value = Double.isFinite(fraction) && fraction >= 0 ? fraction : carbSizeMag;
        return new EmpiricalTwinParams(
                isf, crBreakfast, crLunch, crDinner, crNight, csf,
                dia, peak,
                kMeal, kFast, kFruit,
                giPow, giMag, oneU,
                kSlow, fatSlow,
                walkBoost, walkDrop, walkDropTail, walkTail,
                alcDrop, drift,
                trendDecayMin, walkLateDrop,
                alcDelayH, alcSpreadH,
                fatCarbEquiv, driftDawn,
                value, carbSizeSlow, alcScale);
    }

    private EmpiricalTwinParams withLiveTerms(double newTrendDecayMin, double newWalkLateDrop,
                                              double newAlcDelayH, double newAlcSpreadH,
                                              double newWalkBoost) {
        return new EmpiricalTwinParams(
                isf, crBreakfast, crLunch, crDinner, crNight, csf,
                dia, peak,
                kMeal, kFast, kFruit,
                giPow, giMag, oneU,
                kSlow, fatSlow,
                newWalkBoost, walkDrop, walkDropTail, walkTail,
                alcDrop, drift,
                newTrendDecayMin, newWalkLateDrop,
                newAlcDelayH, newAlcSpreadH,
                fatCarbEquiv, driftDawn,
                carbSizeMag, carbSizeSlow, alcScale);
    }

    /**
     * These parameters with every drink's fall scaled by {@code fraction}. An unusable or negative
     * value keeps the one in force; 1 is the figure {@code params.json} fitted.
     */
    public EmpiricalTwinParams withAlcoholScale(double fraction) {
        double value = Double.isFinite(fraction) && fraction >= 0 ? fraction : alcScale;
        return new EmpiricalTwinParams(
                isf, crBreakfast, crLunch, crDinner, crNight, csf,
                dia, peak,
                kMeal, kFast, kFruit,
                giPow, giMag, oneU,
                kSlow, fatSlow,
                walkBoost, walkDrop, walkDropTail, walkTail,
                alcDrop, drift,
                trendDecayMin, walkLateDrop,
                alcDelayH, alcSpreadH,
                fatCarbEquiv, driftDawn,
                carbSizeMag, carbSizeSlow, value);
    }

    /** The carb ratio for a meal at {@code localHour}: that clock hour's meal window, lunch's if none. */
    public double crAt(double localHour) {
        MealWindow w = MealWindow.fromHour((int) Math.floor(localHour)).orElse(MealWindow.LUNCH);
        return switch (w) {
            case BREAKFAST -> crBreakfast;
            case LUNCH -> crLunch;
            case DINNER -> crDinner;
            case NIGHT -> crNight;
        };
    }

    /** {@link #forUser(Double, Double, Map, double, double)} with one carb ratio for every window. */
    public static EmpiricalTwinParams forUser(Double isfMmolPerUnit, Double gramsPerUnitNow,
                                              double diaHours, double peakMinutes) {
        return forUser(isfMmolPerUnit, gramsPerUnitNow, Map.of(), diaHours, peakMinutes);
    }

    /**
     * {@link #defaults()} with the dosing parameters replaced by the user's own: ISF, carb ratio per
     * meal window and the action profile of their rapid insulin. The defaults for those were one
     * person's values, and a forecast drawn with them for anyone else is off by the ratio of the two
     * sensitivities.
     *
     * <p>A missing or implausible input keeps the default for that parameter. Each window takes its
     * own ratio from {@code windowGramsPerUnit}, else the ratio in force now ({@code gramsPerUnitNow}),
     * else its default; the fast-sugar rise follows from the ISF and the ratio in force now as
     * {@code isf / gramsPerUnitNow}. The shape parameters (absorption times, GI exponents, walk and
     * alcohol effects) are not personal settings and stay at their defaults.</p>
     *
     * @param isfMmolPerUnit     ISF [mmol/L per U], or null
     * @param gramsPerUnitNow    the carb ratio in force now, i.e. the current meal window's [g per U],
     *                           or null
     * @param windowGramsPerUnit per-window carb ratios [g per U]; absent or implausible windows fall back
     * @param diaHours           rapid-insulin duration of action [h]
     * @param peakMinutes        rapid-insulin activity peak [min]
     */
    public static EmpiricalTwinParams forUser(Double isfMmolPerUnit, Double gramsPerUnitNow,
                                              Map<MealWindow, Double> windowGramsPerUnit,
                                              double diaHours, double peakMinutes) {
        EmpiricalTwinParams d = defaults();
        Map<MealWindow, Double> byWindow = windowGramsPerUnit == null ? Map.of() : windowGramsPerUnit;
        boolean hasIsf = plausibleIsf(isfMmolPerUnit);
        boolean hasCr  = plausibleCr(gramsPerUnitNow);
        double isf  = hasIsf ? isfMmolPerUnit * EmpiricalTwinEngine.MGDL_PER_MMOL : d.isf();
        double crBreakfast = windowCr(byWindow.get(MealWindow.BREAKFAST), gramsPerUnitNow, d.crBreakfast());
        double crLunch     = windowCr(byWindow.get(MealWindow.LUNCH), gramsPerUnitNow, d.crLunch());
        double crDinner    = windowCr(byWindow.get(MealWindow.DINNER), gramsPerUnitNow, d.crDinner());
        double crNight     = windowCr(byWindow.get(MealWindow.NIGHT), gramsPerUnitNow, d.crNight());
        double csf  = hasIsf || hasCr ? isf / (hasCr ? gramsPerUnitNow : 10.0) : d.csf();
        double dia  = Double.isFinite(diaHours) && diaHours > 0 ? diaHours * 60.0 : d.dia();
        double peak = Double.isFinite(peakMinutes) && peakMinutes > 0 ? peakMinutes : d.peak();
        return new EmpiricalTwinParams(
                isf, crBreakfast, crLunch, crDinner, crNight, csf,
                dia, peak,
                d.kMeal(), d.kFast(), d.kFruit(),
                d.giPow(), d.giMag(), d.oneU(),
                d.kSlow(), d.fatSlow(),
                d.walkBoost(), d.walkDrop(), d.walkDropTail(), d.walkTail(),
                d.alcDrop(), d.drift(),
                d.trendDecayMin(), d.walkLateDrop(),
                d.alcDelayH(), d.alcSpreadH(),
                d.fatCarbEquiv(), d.driftDawn(),
                d.carbSizeMag(), d.carbSizeSlow(), d.alcScale());
    }

    /**
     * Which of the user's dosing settings {@link #forUser} had to substitute a default for, named
     * for a person to read, in a stable order. Empty when the forecast is drawn entirely from the
     * user's own numbers.
     *
     * <p>Those defaults are one person's: an ISF of 27 mg/dL per U and carb ratios of 7 and 10 g per
     * U. A forecast drawn with them for anyone else is wrong by the ratio of the two
     * sensitivities, and nothing in the response said that a substitution had happened. A carb
     * ratio outside {@link #MIN_PLAUSIBLE_CR} to {@link #MAX_PLAUSIBLE_CR} g per U is treated as
     * missing, which is what makes a saved 2.0 - a plausible enough number for someone very
     * insulin-sensitive - fall back silently.</p>
     *
     * @see #forUser(Double, Double, Map, double, double)
     */
    public static List<String> uncalibratedDosingInputs(Double isfMmolPerUnit, Double gramsPerUnitNow,
                                                        Map<MealWindow, Double> windowGramsPerUnit) {
        Map<MealWindow, Double> byWindow = windowGramsPerUnit == null ? Map.of() : windowGramsPerUnit;
        List<String> missing = new ArrayList<>();
        if (!plausibleIsf(isfMmolPerUnit)) {
            missing.add("insulin sensitivity");
        }
        boolean anyWindowFellBack = false;
        for (MealWindow w : MealWindow.values()) {
            anyWindowFellBack |= !plausibleCr(byWindow.get(w)) && !plausibleCr(gramsPerUnitNow);
        }
        if (anyWindowFellBack) {
            missing.add("carb ratio");
        }
        return List.copyOf(missing);
    }

    /** Smallest carb ratio treated as a real setting rather than a missing one [g per U]. */
    public static final double MIN_PLAUSIBLE_CR = 3.0;
    /** Largest carb ratio treated as a real setting rather than a missing one [g per U]. */
    public static final double MAX_PLAUSIBLE_CR = 30.0;

    private static boolean plausibleIsf(Double v) {
        return v != null && Double.isFinite(v) && v > 0;
    }

    private static boolean plausibleCr(Double v) {
        return v != null && Double.isFinite(v) && v >= MIN_PLAUSIBLE_CR && v <= MAX_PLAUSIBLE_CR;
    }

    private static double windowCr(Double windowValue, Double now, double fallback) {
        return plausibleCr(windowValue) ? windowValue : plausibleCr(now) ? now : fallback;
    }
}
