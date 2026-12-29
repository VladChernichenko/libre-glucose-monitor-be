package che.glucosemonitorbe.entity;

import che.glucosemonitorbe.domain.PredictionEngine;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;
import java.util.UUID;

@Setter
@Getter
@Entity
// Only changed columns are written, so a concurrent write of weight or time zone cannot put back
// coefficients that were restored after its row was read.
@DynamicUpdate
@Table(name = "user_settings")
public class UserSettings {

    private static final double DEFAULT_ISF = 1.0;

    /** The carb coefficient a new settings row gets in every meal window [mmol/L per 10 g carbs]. */
    public static final double DEFAULT_CSF = 2.0;

    // Getters and Setters
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    
    @Column(name = "user_id", nullable = false)
    private UUID userId;
    
    /**
     * Carb coefficient for 05:00-11:00: mmol/L glucose rises per 10 g carbohydrate without insulin.
     * New rows default every window to 2.0. NULL = no coefficient, hence no ratio (dosing is refused).
     */
    @Column(name = "csf_breakfast")
    private Double csfBreakfast = DEFAULT_CSF;

    /** Carb coefficient for 11:00-16:00 [mmol/L per 10 g]. NULL = no coefficient for this window. */
    @Column(name = "csf_lunch")
    private Double csfLunch = DEFAULT_CSF;

    /** Carb coefficient for 16:00-22:00 [mmol/L per 10 g]. NULL = no coefficient for this window. */
    @Column(name = "csf_dinner")
    private Double csfDinner = DEFAULT_CSF;

    /** Carb coefficient for 22:00-05:00 [mmol/L per 10 g]. NULL = no coefficient for this window. */
    @Column(name = "csf_night")
    private Double csfNight = DEFAULT_CSF;

    @Column(name = "carb_half_life", nullable = false)
    private Integer carbHalfLife = 45;
    
    @Column(name = "max_cob_duration", nullable = false)
    private Integer maxCOBDuration = 240;

    /** Body weight in kg - used for Hovorka model volume-of-distribution scaling (VG, VI).
     *  NULL = population default 70 kg is applied automatically. */
    @Column(name = "body_weight_kg")
    private Double bodyWeightKg;

    /** ISF for 05:00-11:00 [mmol/L per unit]. */
    @Column(name = "isf_breakfast")
    private Double isfBreakfast = DEFAULT_ISF;

    /** ISF for 11:00-16:00 [mmol/L per unit]. */
    @Column(name = "isf_lunch")
    private Double isfLunch = DEFAULT_ISF;

    /** ISF for 16:00-22:00 [mmol/L per unit]. */
    @Column(name = "isf_dinner")
    private Double isfDinner = DEFAULT_ISF;

    /**
     * The user's IANA time-zone id (e.g. {@code Europe/Berlin}), as reported by the client.
     * Authoritative over {@link #utcOffsetMinutes} because it resolves the offset per instant, and a
     * 30-day calibration window spans a DST transition twice a year.
     */
    @Column(name = "timezone", length = 64)
    private String timezone;

    /**
     * The user's UTC offset in minutes EAST of UTC (UTC+4 = 240); null until a dashboard request
     * reports it. {@code notes.timestamp} stores local wall time while {@code cgm_readings} stores
     * true UTC epochs, so the nightly calibration needs this to put both on one clock.
     */
    @Column(name = "utc_offset_minutes")
    private Integer utcOffsetMinutes;

    @Column(name = "isf_night")
    private Double isfNight = DEFAULT_ISF;

    /** Which engine forecasts the dashboard prediction path. */
    @Enumerated(EnumType.STRING)
    @Column(name = "prediction_engine", nullable = false, length = 16)
    private PredictionEngine predictionEngine = PredictionEngine.HOVORKA;

    /** Correction target glucose (mmol/L). */
    @Column(name = "target_glucose_mmol", nullable = false)
    private Double targetGlucoseMmol = 5.55;

    /** Rescue carbs (g) suggested when treating a hypo. */
    @Column(name = "rescue_carbs_g", nullable = false)
    private Integer rescueCarbsG = 15;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
    
    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
    
    // Constructors
    public UserSettings() {
        this.carbHalfLife = 45;
        this.maxCOBDuration = 240;
    }

    public UserSettings(UUID userId) {
        this.userId = userId;
        this.carbHalfLife = 45;
        this.maxCOBDuration = 240;
    }
    
    public UserSettings(UUID userId, Double isf, Integer carbHalfLife, Integer maxCOBDuration) {
        this.userId = userId;
        this.isfBreakfast = isf;
        this.isfLunch = isf;
        this.isfDinner = isf;
        this.isfNight = isf;
        this.carbHalfLife = carbHalfLife;
        this.maxCOBDuration = maxCOBDuration;
    }


    /** Puts one ISF in all four meal windows. */
    public void setAllWindowIsf(Double isf) {
        this.isfBreakfast = isf;
        this.isfLunch = isf;
        this.isfDinner = isf;
        this.isfNight = isf;
    }
}
