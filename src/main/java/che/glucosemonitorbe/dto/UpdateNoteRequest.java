package che.glucosemonitorbe.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

public class UpdateNoteRequest {
    
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime timestamp;
    
    @JsonAlias("carbsGrams")
    private Double carbs;
    @JsonAlias("insulinUnits")
    private Double insulin;
    private String meal;
    private String comment;
    @JsonAlias({"glucoseLevel", "glucoseMmolL"})
    private Double glucoseValue;
    private String detailedInput;
    private String insulinDose;
    private Boolean mockData;
    private String absorptionMode;
    /** Note category: "normal" or "long_acting". Null leaves the existing value unchanged. */
    private String type;

    /** Serialised nutrition-profile JSON. When non-blank, stored directly on the note (same path as create). */
    private String nutritionProfile;

    // Constructors
    public UpdateNoteRequest() {}
    
    // Getters and Setters
    public LocalDateTime getTimestamp() {
        return timestamp;
    }
    
    public void setTimestamp(LocalDateTime timestamp) {
        this.timestamp = timestamp;
    }
    
    public Double getCarbs() {
        return carbs;
    }
    
    public void setCarbs(Double carbs) {
        this.carbs = carbs;
    }
    
    public Double getInsulin() {
        return insulin;
    }
    
    public void setInsulin(Double insulin) {
        this.insulin = insulin;
    }
    
    public String getMeal() {
        return meal;
    }
    
    public void setMeal(String meal) {
        this.meal = meal;
    }
    
    public String getComment() {
        return comment;
    }
    
    public void setComment(String comment) {
        this.comment = comment;
    }
    
    public Double getGlucoseValue() {
        return glucoseValue;
    }
    
    public void setGlucoseValue(Double glucoseValue) {
        this.glucoseValue = glucoseValue;
    }
    
    public String getDetailedInput() {
        return detailedInput;
    }
    
    public void setDetailedInput(String detailedInput) {
        this.detailedInput = detailedInput;
    }
    
    public String getInsulinDose() {
        return insulinDose;
    }
    
    public void setInsulinDose(String insulinDose) {
        this.insulinDose = insulinDose;
    }

    public Boolean getMockData() {
        return mockData;
    }

    public void setMockData(Boolean mockData) {
        this.mockData = mockData;
    }

    public String getAbsorptionMode() {
        return absorptionMode;
    }

    public void setAbsorptionMode(String absorptionMode) {
        this.absorptionMode = absorptionMode;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getNutritionProfile() {
        return nutritionProfile;
    }

    public void setNutritionProfile(String nutritionProfile) {
        this.nutritionProfile = nutritionProfile;
    }

    private String activityType;
    private String intensity;
    private Integer durationMin;

    public String getActivityType() { return activityType; }
    public void setActivityType(String activityType) { this.activityType = activityType; }
    public String getIntensity() { return intensity; }
    public void setIntensity(String intensity) { this.intensity = intensity; }
    public Integer getDurationMin() { return durationMin; }
    public void setDurationMin(Integer durationMin) { this.durationMin = durationMin; }

    /** Injection site code for an insulin note; null leaves the stored site unchanged. */
    private String siteZone;

    public String getSiteZone() { return siteZone; }
    public void setSiteZone(String siteZone) { this.siteZone = siteZone; }

    /**
     * Server-side only: {@link che.glucosemonitorbe.service.NoteNutritionPreparer} already tried the
     * food lookup outside the transaction and it failed, so the save must not try again inside it.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean nutritionLookupDone;

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isNutritionLookupDone() { return nutritionLookupDone; }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public void setNutritionLookupDone(boolean nutritionLookupDone) { this.nutritionLookupDone = nutritionLookupDone; }
}
