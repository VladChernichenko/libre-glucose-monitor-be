package che.glucosemonitorbe.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "app.features")
@Data
public class FeatureToggleConfig {
    
    // Feature toggles for different services
    private boolean glucoseCalculationsEnabled = false;
    private boolean nutritionAwarePredictionEnabled = false;

    // Hovorka 2-compartment ODE model (replaces OpenAPS exponential path when enabled)
    // Off by default - toggle on per-environment after validation
    private boolean hovorkaModelEnabled = false;

    // Meal absorption in the Hovorka forecast: per-meal Gamma kernels instead of the Dalla Man gut.
    // On: Gamma beat Dalla Man on replayed meal forecasts; false falls back to Dalla Man.
    private boolean gammaAbsorptionEnabled = true;

    // Per-user "digital twin": nightly ML calibration of the prediction model from
    // predicted-vs-actual CGM error. Applied to PREDICTIONS ONLY (never to dosing settings).
    // Each user's twin only takes effect once it beats the un-calibrated model out-of-sample.
    private boolean digitalTwinEnabled = false;

    // Unlogged-event detector: periodic scan flagging windows whose glucose move the logged inputs
    // don't explain (probable unlogged/under-estimated food or insulin). Feeds user confirmation and
    // digital-twin calibration down-weighting. Follows the digital-twin convention (off here, enabled
    // per-environment in application.yml).
    private boolean glycemicEventDetectionEnabled = false;

    // Activity logging: user-logged activity notes (type/intensity/duration) feed the glucose model's
    // activity signal a(t). When off, activity notes may still be stored but are not consumed by
    // prediction/detector/calibration. Enabled per-environment in application.yml.
    private boolean activityLoggingEnabled = false;

    // Hypo rescue-carb logging: prompt the user to log fast carbs when glucose drops below
    // 3.9 mmol/L. Off here, enabled per-environment in application.yml, matching the convention
    // used by digital-twin-enabled and glycemic-event-detection-enabled.
    private boolean hypoRescueLoggingEnabled = false;

    // Empirical twin as a dashboard forecast engine (user_settings.prediction_engine EMPIRICAL / BOTH).
    // Its parameters were hand-tuned on one person's data, so it stays off until validated more
    // widely: when off, every user forecasts with Hovorka and the setting can only be HOVORKA.
    private boolean empiricalTwinEnabled = false;

    // Alcohol's effect in the empirical twin moves from the v2.4 window of 2-10 h after the drink to
    // 11-15 h, where the only controlled study found it: no overnight difference, then hypoglycaemia
    // after the next morning's breakfast. Inert until alcohol is logged in a form the twin reads -
    // nothing currently maps a note onto its ALCOHOL event.
    private boolean alcoholMorningWindowEnabled = true;

    // A fatty meal in the empirical twin carries extra glucose on its slow curve, not only a delay.
    // v2.4 leaves a pizza's forecast with the same area under the curve as a lean meal of the same
    // carbs; the literature's predominant finding for dietary fat is late postprandial
    // hyperglycaemia. Only acts where the meal records a weight of fat.
    private boolean fatMagnitudeEnabled = true;

    // An alcohol-tagged note reaches the empirical twin as one drink. Nothing mapped a note onto the
    // twin's ALCOHOL event before, so its alcohol term was unreachable in a live forecast. A tag
    // carries no count, so one per note under-states an evening of several.
    private boolean alcoholFromNotesEnabled = true;

    // Every drink's fall is halved from the figure params.json fitted on one lager on one evening.
    // Switching this off restores the full 40 mg/dL per drink; it does not touch the 11-15 h window.
    private boolean alcoholHalvedEnabled = true;

    // History dose and the 20% banner on the chat meal card (spec 2026-10-30 6.6): median units/gram of
    // similar past meals vs the calculator. Advisory only, never changes settings. Default on.
    private boolean historyDoseEnabled = true;

    // Personal insulin action curve: a per-user peak / duration for the user's rapid insulin, fitted
    // from their own corrections in the nightly twin calibration and used in forecasts once it beats
    // the catalog curve out-of-sample. Off by default until validated on real data.
    private boolean personalInsulinCurveEnabled = false;

    // Switch A: the pre-bolus wait is chosen by time in the tight range (TightRangeWaitScore) instead
    // of the squared-deviation cost. Off by default.
    private boolean tightRangeWaitScoringEnabled = false;

    // Switch B: the twin fits a person-wide meal absorption speed (tMaxGScale) with the meal scale and
    // applies it to the Gamma kernels. Needs gamma-absorption-enabled too. Off by default.
    private boolean twinAbsorptionSpeedEnabled = false;

    // Switch C: learned per-food speed/strength factors (APPLIED rows) reshape that food's meals in the
    // Gamma forecast. Needs gamma-absorption-enabled too. Off by default.
    private boolean personalFoodResponseEnabled = false;

    // Verification of accepted coefficients by forecast: an accept opens a 3-day check, further accepts
    // wait until it is closed, and one ISF proposal moves at most 20%. Off by default.
    private boolean coefficientVerificationEnabled = false;

    // Coefficient proposals from the digital twin: the nightly fit also stores per-meal-window scales.
    // Needs digital-twin-enabled and coefficient-verification-enabled too. application.yml turns it on.
    private boolean twinProposalsEnabled = false;

    /** On only together with the digital twin and coefficient verification. */
    public boolean isTwinProposalsEnabled() {
        return twinProposalsEnabled && digitalTwinEnabled && coefficientVerificationEnabled;
    }

}
