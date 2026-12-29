package che.glucosemonitorbe.config;

import che.glucosemonitorbe.forecast.ForecastReliability;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Tunables for hiding a forecast that isn't reliable ({@link ForecastReliability}). Defaults here
 * match application.yml and {@link ForecastReliability.Thresholds#defaults()}.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.forecast-reliability")
public class ForecastReliabilityProperties {
    /** Off: no reliability is computed and every forecast, banner and correction shows as before. */
    private boolean enabled = true;
    /**
     * While a forecast is hidden, still show the forecast-based low warnings (fast carbs advised, a
     * dip ahead). Lows from the current reading (low now, treating a low) always show.
     */
    private boolean keepLowWarnings = false;
    /** Carbs, rapid insulin or activity logged this recently count as "something logged". */
    private int inputLookbackMinutes = 180;
    /** How far back the lowest reading is looked for when judging a rebound. */
    private int reboundLookbackMinutes = 120;

    private double minScore = 0.5;
    private double calmTrendMmolPerMin = 0.04;
    private double unexplainedTrendMmolPerMin = 0.09;
    private double idleCobGrams = 5.0;
    private double idleIobUnits = 0.3;
    private double lowMmol = 4.5;
    private double reboundRiseStartMmol = 1.0;
    private double reboundRiseFullMmol = 3.0;
    private double disagreeStartMmol = 2.0;
    private double disagreeFullMmol = 4.0;
    /**
     * No forecast until this many of the user's last 15 scored meals were forecast right, at both 1 h and 2 h: until then
     * the app has not shown it can forecast this user. 0 turns the gate off.
     */
    private int minGoodMealsToForecast = 10;
    /** The forecast reaches only as far as more than this share of past forecasts hit (0 = no limit). */
    private double horizonMinHitRate = 0.6;
    /** Past forecasts a horizon needs before its hit share counts. */
    private int horizonMinChecks = 20;

    public ForecastReliability.Thresholds thresholds() {
        return new ForecastReliability.Thresholds(minScore, calmTrendMmolPerMin, unexplainedTrendMmolPerMin,
                idleCobGrams, idleIobUnits, lowMmol, reboundRiseStartMmol, reboundRiseFullMmol,
                disagreeStartMmol, disagreeFullMmol, minGoodMealsToForecast);
    }
}
