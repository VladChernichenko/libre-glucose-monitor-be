package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.domain.PredictionEngine;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import che.glucosemonitorbe.sick.SickProfile;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

import org.springframework.beans.BeanUtils;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

@Setter
@Getter
public class UserSettingsDTO {

    // Getters and Setters
    private UUID id;
    private UUID userId;
    /** Carb coefficient for 05:00-11:00 [mmol/L per 10 g carbs, no insulin]; 0.2-10. NULL on input = leave unchanged. */
    @DecimalMin(value = "0.2", message = "csfBreakfast must be between 0.2 and 10.0")
    @DecimalMax(value = "10.0", message = "csfBreakfast must be between 0.2 and 10.0")
    private Double csfBreakfast;
    /** Carb coefficient for 11:00-16:00 [mmol/L per 10 g carbs, no insulin]; 0.2-10. NULL on input = leave unchanged. */
    @DecimalMin(value = "0.2", message = "csfLunch must be between 0.2 and 10.0")
    @DecimalMax(value = "10.0", message = "csfLunch must be between 0.2 and 10.0")
    private Double csfLunch;
    /** Carb coefficient for 16:00-22:00 [mmol/L per 10 g carbs, no insulin]; 0.2-10. NULL on input = leave unchanged. */
    @DecimalMin(value = "0.2", message = "csfDinner must be between 0.2 and 10.0")
    @DecimalMax(value = "10.0", message = "csfDinner must be between 0.2 and 10.0")
    private Double csfDinner;
    /** Carb coefficient for 22:00-05:00 [mmol/L per 10 g carbs, no insulin]; 0.2-10. NULL on input = leave unchanged. */
    @DecimalMin(value = "0.2", message = "csfNight must be between 0.2 and 10.0")
    @DecimalMax(value = "10.0", message = "csfNight must be between 0.2 and 10.0")
    private Double csfNight;
    /** IANA zone id (e.g. "Europe/Berlin"); authoritative over utcOffsetMinutes, DST-aware. */
    private String timezone;
    /** Minutes EAST of UTC (UTC+4 = 240); fallback when timezone is absent or unparseable. */
    private Integer utcOffsetMinutes;
    /** Minutes. Also accepted as {@code carbHalfLifeMinutes}. */
    @JsonAlias("carbHalfLifeMinutes")
    private Integer carbHalfLife;
    /** Minutes. Also accepted as {@code maxCobDurationMinutes}. */
    @JsonAlias("maxCobDurationMinutes")
    private Integer maxCOBDuration;
    /** Body weight in kg - used for Hovorka model VG/VI scaling. NULL = 70 kg population default. */
    private Double bodyWeightKg;
    /** ISF for 05:00-11:00 [mmol/L per unit]. NULL on input = leave unchanged. */
    private Double isfBreakfast;
    /** ISF for 11:00-16:00 [mmol/L per unit]. NULL on input = leave unchanged. */
    private Double isfLunch;
    /** ISF for 16:00-22:00 [mmol/L per unit]. NULL on input = leave unchanged. */
    private Double isfDinner;
    /** ISF for 22:00-05:00 [mmol/L per unit]. NULL on input = leave unchanged. */
    private Double isfNight;

    /** Dashboard forecast engine. NULL = {@link PredictionEngine#HOVORKA}. */
    private PredictionEngine predictionEngine;

    /** Value used when a client or stored row carries no target. */
    public static final double DEFAULT_TARGET_GLUCOSE_MMOL = 5.55;

    /** Correction target glucose (mmol/L), 4.4-10.0. NULL on input = leave unchanged. */
    @DecimalMin(value = "4.4", message = "targetGlucoseMmol must be between 4.4 and 10.0")
    @DecimalMax(value = "10.0", message = "targetGlucoseMmol must be between 4.4 and 10.0")
    private Double targetGlucoseMmol;

    /** Rescue carbs (g) for hypo treatment, 5-40. NULL on input = leave unchanged. */
    @Min(value = 5, message = "rescueCarbsG must be between 5 and 40")
    @Max(value = 40, message = "rescueCarbsG must be between 5 and 40")
    private Integer rescueCarbsG;

    /** Illness profile attached by the settings service on read; never serialised, never read from clients. */
    @JsonIgnore
    private SickProfile sickProfile = SickProfile.EMPTY;

    // Constructors
    public UserSettingsDTO() {}

    /** {@code isf} fills all four meal windows; bodyWeightKg defaults to null (population 70 kg). */
    public UserSettingsDTO(UUID id, UUID userId, Double isf, Integer carbHalfLife, Integer maxCOBDuration) {
        this(id, userId, isf, carbHalfLife, maxCOBDuration, null);
    }

    public UserSettingsDTO(UUID id, UUID userId, Double isf, Integer carbHalfLife, Integer maxCOBDuration, Double bodyWeightKg) {
        this.id = id;
        this.userId = userId;
        this.carbHalfLife = carbHalfLife;
        this.maxCOBDuration = maxCOBDuration;
        this.bodyWeightKg = bodyWeightKg;
        setAllWindowIsf(isf);
    }

    /** {@code isf} fills the windows whose own value is null. */
    public UserSettingsDTO(UUID id, UUID userId, Double isf, Integer carbHalfLife, Integer maxCOBDuration,
                           Double bodyWeightKg, Double isfBreakfast, Double isfLunch, Double isfDinner) {
        this(id, userId, isf, carbHalfLife, maxCOBDuration, bodyWeightKg,
                isfBreakfast, isfLunch, isfDinner, null);
    }

    public UserSettingsDTO(UUID id, UUID userId, Double isf, Integer carbHalfLife, Integer maxCOBDuration,
                           Double bodyWeightKg, Double isfBreakfast, Double isfLunch, Double isfDinner, Double isfNight) {
        this(id, userId, isf, carbHalfLife, maxCOBDuration, bodyWeightKg);
        if (isfBreakfast != null) this.isfBreakfast = isfBreakfast;
        if (isfLunch != null) this.isfLunch = isfLunch;
        if (isfDinner != null) this.isfDinner = isfDinner;
        if (isfNight != null) this.isfNight = isfNight;
    }

    /** Puts one ISF in all four meal windows. */
    @JsonIgnore
    public void setAllWindowIsf(Double isf) {
        this.isfBreakfast = isf;
        this.isfLunch = isf;
        this.isfDinner = isf;
        this.isfNight = isf;
    }

    /**
     * The mean of the four window ISFs: the model's internal reference point for scaling meals, not a
     * setting. Null when no window has a value.
     */
    @JsonIgnore
    public Double getReferenceIsf() {
        double sum = 0;
        int n = 0;
        for (MealWindow w : MealWindow.values()) {
            Double isf = getWindowIsf(w);
            if (isf != null && isf > 0) {
                sum += isf;
                n++;
            }
        }
        return n == 0 ? null : sum / n;
    }

    /**
     * Returns the ISF (mmol/L per unit) in effect at {@code time}: its meal window's value,
     * scaled by the illness multiplier at {@code time}. Null when that window has none.
     */
    public Double getEffectiveIsf(LocalDateTime time) {
        Double base = getWindowIsf(time);
        return base == null ? null : base * sickMultiplierAt(time);
    }

    /**
     * The ISF the user's settings give for {@code time}'s meal window, without the illness
     * multiplier. Null when that window has none or {@code time} is null.
     */
    public Double getWindowIsf(LocalDateTime time) {
        return MealWindow.fromTimestamp(time).map(this::getWindowIsf).orElse(null);
    }

    /** The carb coefficient set for {@code window}; null when that window has none (no other window stands in). */
    public Double getCsf(MealWindow window) {
        return switch (window) {
            case BREAKFAST -> csfBreakfast;
            case LUNCH -> csfLunch;
            case DINNER -> csfDinner;
            case NIGHT -> csfNight;
        };
    }

    /** The carb coefficient for {@code time}'s meal window; null when none or {@code time} is null. */
    public Double getWindowCsf(LocalDateTime time) {
        return MealWindow.fromTimestamp(time).map(this::getCsf).orElse(null);
    }

    /** The ISF set for {@code window}, without the illness multiplier; no other window stands in. */
    public Double getWindowIsf(MealWindow window) {
        return switch (window) {
            case BREAKFAST -> isfBreakfast;
            case LUNCH -> isfLunch;
            case DINNER -> isfDinner;
            case NIGHT -> isfNight;
        };
    }

    /**
     * The calculated carb ratio for {@code window}: {@code 10 * ISF / CSF} [g/U]. Null when either input
     * is missing or not positive (no other window stands in).
     */
    public Double getWindowGramsPerUnit(MealWindow window) {
        return ratio(getWindowIsf(window), getCsf(window));
    }

    /** The calculated g/U for {@code time}'s meal window, without the illness multiplier; null when {@code time} is null. */
    public Double getWindowGramsPerUnit(LocalDateTime time) {
        return MealWindow.fromTimestamp(time)
                .map(this::getWindowGramsPerUnit)
                .orElse(null);
    }

    /**
     * Carb ratio (g/U) in effect at {@code time}: {@code 10 * effective ISF / CSF}. The illness multiplier
     * acts once, through the effective ISF; the coefficient is never scaled.
     */
    public Double getEffectiveGramsPerUnit(LocalDateTime time) {
        return ratio(getEffectiveIsf(time), getWindowCsf(time));
    }

    /** Every window's effective g/U at {@code time}; windows with no ratio are absent. */
    @JsonIgnore
    public Map<MealWindow, Double> getEffectiveGramsPerUnitByWindow(LocalDateTime time) {
        double multiplier = sickMultiplierAt(time);
        Map<MealWindow, Double> byWindow = new EnumMap<>(MealWindow.class);
        for (MealWindow w : MealWindow.values()) {
            Double isfW = getWindowIsf(w);
            Double r = ratio(isfW == null ? null : isfW * multiplier, getCsf(w));
            if (r != null) {
                byWindow.put(w, r);
            }
        }
        return byWindow;
    }

    /**
     * Sets {@code window}'s coefficient so the calculated ratio equals {@code gramsPerUnit}:
     * {@code CSF = 10 * window ISF / gramsPerUnit}. Call after the ISF is set. Null (or an unusable ISF) gives null.
     */
    public void setCsfFromRatio(MealWindow window, Double gramsPerUnit) {
        Double isfW = getWindowIsf(window);
        Double csf = (gramsPerUnit == null || gramsPerUnit <= 0 || isfW == null || isfW <= 0)
                ? null : 10.0 * isfW / gramsPerUnit;
        switch (window) {
            case BREAKFAST -> csfBreakfast = csf;
            case LUNCH -> csfLunch = csf;
            case DINNER -> csfDinner = csf;
            case NIGHT -> csfNight = csf;
        }
    }

    /** Calculated window ratio for the clients (read-only; ignored on input). */
    @JsonProperty(value = "gramsPerUnitBreakfast", access = JsonProperty.Access.READ_ONLY)
    public Double getGramsPerUnitBreakfast() { return getWindowGramsPerUnit(MealWindow.BREAKFAST); }

    @JsonProperty(value = "gramsPerUnitLunch", access = JsonProperty.Access.READ_ONLY)
    public Double getGramsPerUnitLunch() { return getWindowGramsPerUnit(MealWindow.LUNCH); }

    @JsonProperty(value = "gramsPerUnitDinner", access = JsonProperty.Access.READ_ONLY)
    public Double getGramsPerUnitDinner() { return getWindowGramsPerUnit(MealWindow.DINNER); }

    @JsonProperty(value = "gramsPerUnitNight", access = JsonProperty.Access.READ_ONLY)
    public Double getGramsPerUnitNight() { return getWindowGramsPerUnit(MealWindow.NIGHT); }

    private static Double ratio(Double isf, Double csf) {
        return (isf == null || csf == null || isf <= 0 || csf <= 0) ? null : 10.0 * isf / csf;
    }

    /** Shallow copy carrying {@code profile}; the receiver (possibly a cached instance) is not mutated. */
    public UserSettingsDTO withSickProfile(SickProfile profile) {
        UserSettingsDTO copy = new UserSettingsDTO();
        BeanUtils.copyProperties(this, copy);
        copy.setSickProfile(profile);
        return copy;
    }

    private double sickMultiplierAt(LocalDateTime time) {
        return (sickProfile == null ? SickProfile.EMPTY : sickProfile).isfMultiplierAt(time);
    }

    // Unit-bearing names, sent next to the old ones while clients move over. Requests accept both
    // (see the @JsonAlias on each field). The old names go once every client reads the new ones.

    /** {@code carbHalfLife} in minutes. */
    @JsonProperty(value = "carbHalfLifeMinutes", access = JsonProperty.Access.READ_ONLY)
    public Integer getCarbHalfLifeMinutes() {
        return carbHalfLife;
    }

    /** {@code maxCOBDuration} in minutes. */
    @JsonProperty(value = "maxCobDurationMinutes", access = JsonProperty.Access.READ_ONLY)
    public Integer getMaxCobDurationMinutes() {
        return maxCOBDuration;
    }
}
