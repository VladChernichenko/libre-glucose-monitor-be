package che.glucosemonitorbe.hovorka;

import che.glucosemonitorbe.coefficients.TwinConversion;
import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.InsulinDose;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.dto.TestWindowRatios;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * Writing the twin's scales into the settings must forecast what the twin forecast: (settings,
 * isfScale s, agScale a) against (ISF x s, CSF x a, neutral scales), from {@link TwinConversion}.
 */
@ExtendWith(MockitoExtension.class)
class TwinConversionEquivalenceTest {

    @Mock HovorkaParameterService paramService;
    @Mock UserInsulinPreferencesService insulinPrefsService;
    @Mock UserSettingsService userSettingsService;

    private static final UUID USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 17, 12, 0);
    private static final double BASE_ISF = 2.0;
    private static final double CSF = 2.0;
    private static final double WEIGHT = 84.0;
    private static final int MINUTES = 480;

    @ParameterizedTest(name = "gamma={0}, meal={1}g, window ISF={2}, s={3}, a={4}")
    @CsvSource(nullValues = "none", value = {
            "true,  60, 2.6,  1.3, 0.8",
            "true,  60, none, 1.3, 0.8",
            "true,  0,  2.6,  1.3, 0.8",
            "true,  0,  none, 1.3, 0.8",
            "true,  60, 2.6,  0.8, 1.2",
            "true,  60, none, 0.8, 1.2",
            "false, 60, 2.6,  1.3, 0.8",
            "false, 60, none, 1.3, 0.8",
            "false, 0,  2.6,  1.3, 0.8",
            "false, 0,  none, 1.3, 0.8",
            "false, 60, 2.6,  0.8, 1.2",
            "false, 60, none, 0.8, 1.2"})
    void convertedSettingsForecastAsTheTwinDid(boolean gamma, double carbs, Double windowIsf, double s, double a) {
        UserSettingsDTO current = settings(windowIsf);
        // cap 1.0: these scales must not be capped, or the two sides differ by design.
        TwinConversion.Converted converted =
                TwinConversion.convert(current.getWindowIsf(NOW), current.getWindowCsf(NOW), s, a, 1.0);
        UserSettingsDTO applied = settings(windowIsf);
        applied.setIsfLunch(converted.isf());
        applied.setCsfLunch(converted.csf());

        List<PredictionPointDTO> twin = curve(gamma, current, carbs, s, a);
        List<PredictionPointDTO> written = curve(gamma, applied, carbs, 1.0, 1.0);
        List<PredictionPointDTO> unscaled = curve(gamma, current, carbs, 1.0, 1.0);

        assertThat(written).hasSameSizeAs(twin).isNotEmpty();
        double gap = 0, effect = 0;
        for (int i = 0; i < twin.size(); i++) {
            assertThat(written.get(i).getRawPredictedGlucose())
                    .as("at %s", twin.get(i).getTimestamp())
                    .isCloseTo(twin.get(i).getRawPredictedGlucose(), within(0.1));
            gap = Math.max(gap, Math.abs(written.get(i).getRawPredictedGlucose() - twin.get(i).getRawPredictedGlucose()));
            effect = Math.max(effect, Math.abs(twin.get(i).getRawPredictedGlucose() - unscaled.get(i).getRawPredictedGlucose()));
        }
        // the scales must matter here, or equivalence proves nothing
        assertThat(effect).isGreaterThan(0.5);
        System.out.printf("equivalence gamma=%s carbs=%.0f isf=%s s=%.1f a=%.1f: max gap %.2e, scale effect %.2f%n",
                gamma, carbs, windowIsf, s, a, gap, effect);
    }

    /** A meal (none when {@code carbs} is 0) with its bolus, or a correction alone, both at {@link #NOW}. */
    private List<PredictionPointDTO> curve(boolean gamma, UserSettingsDTO settings, double carbs,
                                           double isfScale, double agScale) {
        DallaManGutModel gutModel = new DallaManGutModel();
        HovorkaGlucosePredictionService service = new HovorkaGlucosePredictionService(
                paramService, new HovorkaOdeSolver(gutModel), new BasalInsulinResolver(),
                insulinPrefsService, gutModel, userSettingsService, PredictionResidualProvider.NONE);
        service.setGammaAbsorptionEnabled(gamma);
        RapidInsulinIobParameters rapid = new RapidInsulinIobParameters(4.0, 55.0);
        lenient().when(insulinPrefsService.getRapidIobParameters(any())).thenReturn(rapid);

        double vG = HovorkaParameters.VG_PER_KG * WEIGHT;
        double f01 = HovorkaParameters.F01_PER_KG * WEIGHT;
        // agScale reaches the forecast through A_G, as HovorkaParameterService.applyScales does it.
        HovorkaParameters params = new HovorkaParameters(vG, f01, f01, HovorkaParameters.EGP0_PER_KG * WEIGHT,
                HovorkaParameters.K12_POP, HovorkaParameters.K21_POP, 45.0 / 1.68,
                HovorkaParameterService.mealMagnitude(BASE_ISF, vG, null) * agScale, BASE_ISF, WEIGHT);

        List<CarbsEntry> meals = carbs > 0
                ? List.of(CarbsEntry.builder().timestamp(NOW).carbs(carbs).build())
                : List.of();
        double units = carbs > 0 ? 5.0 : 2.0;
        double start = carbs > 0 ? 7.0 : 14.0;
        InsulinDose dose = InsulinDose.builder().timestamp(NOW).units(units).build();
        return service.buildPredictionPath(params, rapid, settings, start, NOW, meals, List.of(dose), List.of(),
                USER_ID, MINUTES, ActivityProvider.NONE, 24.0, ActivityGains.NEUTRAL, isfScale, 0.0);
    }

    private static UserSettingsDTO settings(Double windowIsf) {
        UserSettingsDTO s = new UserSettingsDTO();
        s.setAllWindowIsf(BASE_ISF);
        if (windowIsf != null) s.setIsfLunch(windowIsf);
        TestWindowRatios.setAll(s, 10.0);
        s.setCsfLunch(CSF);
        return s;
    }
}
