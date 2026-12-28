package che.glucosemonitorbe.dto;

import che.glucosemonitorbe.assistant.advice.CarbAdvice;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GlucoseCalculationsResponse {
    // Active Carbs (COB)
    private Double activeCarbsOnBoard;
    private String activeCarbsUnit;
    
    // Active Insulin (IOB)
    private Double activeInsulinOnBoard;
    private String activeInsulinUnit;
    
    // 2-Hour Prediction
    private Double twoHourPrediction;
    // 4-Hour Prediction - always the point at exactly 240 min (null if path shorter)
    private Double fourHourPrediction;
    // 8-Hour Prediction - populated only when the HFHP/Dual-Wave path extends beyond 4 h
    private Double eightHourPrediction;
    private String predictionTrend; // 'rising' | 'falling' | 'stable'
    private String predictionUnit;
    
    // Current glucose reading used for calculations
    private Double currentGlucose;
    private String currentGlucoseUnit;
    
    // Calculation metadata
    private LocalDateTime calculatedAt;
    private Double confidence;
    
    // Breakdown of factors contributing to prediction
    private PredictionFactors factors;

    // Minute-by-minute forecast path, typically 4 hours ahead
    private List<PredictionPointDTO> predictionPath;

    // Empirical-twin forecast as a second series; populated only when the user's
    // prediction_engine is BOTH (predictionPath then stays the Hovorka path)
    private List<PredictionPointDTO> empiricalPredictionPath;

    // Fast carbs in advance on a falling forecast (spec §6.13); null when there is no advice
    private CarbAdvice carbAdvice;

    // Dashboard watch strip; null = no strip
    private che.glucosemonitorbe.watch.WatchStrip watch;

    // Sick-mode status with any pending step-up proposal; null when sick mode is off
    private che.glucosemonitorbe.sick.SickModeStatusDTO sickMode;

    // Delayed protein glucose (gluconeogenesis) starting within the forecast; null when none
    private che.glucosemonitorbe.hovorka.ProteinGluconeogenesis.LateRise lateProteinRise;

    // Whether the forecast is reliable enough to show; shown=false means the app hides the forecast
    // line, its 2 h / 4 h numbers and the late-protein note, and the watch strip carries no high
    // banner or correction. Null when the check is switched off or did not run (what-if requests).
    private che.glucosemonitorbe.forecast.ForecastReliability forecastReliability;

    // How far ahead the forecast goes, because that is as far as it has been right for this user; 0 when
    // not even 30 min, null when not limited. The path and the 2 h / 4 h numbers are already cut to it.
    private Integer forecastHorizonMinutes;

    // The user's own dosing settings this forecast had to substitute a default for, named for a
    // person to read ("insulin sensitivity", "carb ratio"); null or empty when it used only their
    // own numbers. The defaults are one person's, so a forecast drawn with them is wrong by the
    // ratio of the two sensitivities - the client should say so rather than show it as fact.
    private List<String> uncalibratedDosingInputs;

    // Set on dashboard requests: whether the user accepted new coefficients (ISF, carb coefficient,
    // carb ratio) less than 3 days ago. The forecast stays visible; clients add a "verifying new
    // coefficients" note while active. Never null on a dashboard request (inactive if unknown).
    private CoefficientsVerificationDTO coefficientsVerification;
}
