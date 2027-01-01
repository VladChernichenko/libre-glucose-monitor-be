package che.glucosemonitorbe.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;
import java.util.UUID;

public class NoteDto {
    
    private UUID id;
    private UUID userId;
    
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime timestamp;
    
    @JsonAlias("carbsGrams")
    private Double carbs;
    @JsonAlias("insulinUnits")
    private Double insulin;
    private String meal;
    private String comment;
    /** Glucose level at note time (mmol/L). Serialized as {@code glucoseValue}; also as {@code glucoseLevel}. */
    @JsonAlias({"glucoseLevel", "glucoseMmolL"})
    private Double glucoseValue;
    private String detailedInput;
    private String insulinDose;
    private String nutritionProfile;
    private String absorptionMode;
    /** Note category: "normal" (default) or "long_acting". */
    private String type;
    private boolean mockData;
    /** Time-limited URL for the meal photo, or {@code null} if this note has no photo. */
    private String photoUrl;
    
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime createdAt;
    
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime updatedAt;
    
    // Constructors
    public NoteDto() {}
    
    public NoteDto(UUID id, UUID userId, LocalDateTime timestamp, Double carbs, Double insulin, String meal) {
        this.id = id;
        this.userId = userId;
        this.timestamp = timestamp;
        this.carbs = carbs;
        this.insulin = insulin;
        this.meal = meal;
    }
    
    // Getters and Setters
    public UUID getId() {
        return id;
    }
    
    public void setId(UUID id) {
        this.id = id;
    }
    
    public UUID getUserId() {
        return userId;
    }
    
    public void setUserId(UUID userId) {
        this.userId = userId;
    }
    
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

    public boolean isMockData() {
        return mockData;
    }

    public void setMockData(boolean mockData) {
        this.mockData = mockData;
    }

    public String getNutritionProfile() {
        return nutritionProfile;
    }

    public void setNutritionProfile(String nutritionProfile) {
        this.nutritionProfile = nutritionProfile;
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

    public String getPhotoUrl() {
        return photoUrl;
    }

    public void setPhotoUrl(String photoUrl) {
        this.photoUrl = photoUrl;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
    
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
    
    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
    
    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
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

    /** Injection site code (e.g. {@code abd_ur}, or {@code unknown}); null when not recorded. */
    private String siteZone;

    public String getSiteZone() { return siteZone; }
    public void setSiteZone(String siteZone) { this.siteZone = siteZone; }

    /** Catalog code of the insulin this dose was; read-only, stamped by the server on save. */
    private String insulinCode;

    public String getInsulinCode() { return insulinCode; }
    public void setInsulinCode(String insulinCode) { this.insulinCode = insulinCode; }

    private Double carbsLow;
    private Double carbsHigh;
    /** JSON array of context tag names, or null. */
    private String contextTags;
    private UUID chatMessageId;

    public Double getCarbsLow() { return carbsLow; }
    public void setCarbsLow(Double carbsLow) { this.carbsLow = carbsLow; }
    public Double getCarbsHigh() { return carbsHigh; }
    public void setCarbsHigh(Double carbsHigh) { this.carbsHigh = carbsHigh; }
    public String getContextTags() { return contextTags; }
    public void setContextTags(String contextTags) { this.contextTags = contextTags; }
    public UUID getChatMessageId() { return chatMessageId; }
    public void setChatMessageId(UUID chatMessageId) { this.chatMessageId = chatMessageId; }

    // Unit-bearing names, sent next to the old ones while clients move over. Requests accept both
    // (see the @JsonAlias on each field). The old names go once every client reads the new ones.

    /** {@code carbs} in grams. */
    @JsonProperty(value = "carbsGrams", access = JsonProperty.Access.READ_ONLY)
    public Double getCarbsGrams() {
        return carbs;
    }

    /** {@code insulin} in insulin units (U). */
    @JsonProperty(value = "insulinUnits", access = JsonProperty.Access.READ_ONLY)
    public Double getInsulinUnits() {
        return insulin;
    }

    /** {@code glucoseValue} in mmol/L. */
    @JsonProperty(value = "glucoseMmolL", access = JsonProperty.Access.READ_ONLY)
    public Double getGlucoseMmolL() {
        return glucoseValue;
    }
}
