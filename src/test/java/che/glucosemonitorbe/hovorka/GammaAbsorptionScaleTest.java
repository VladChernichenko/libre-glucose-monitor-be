package che.glucosemonitorbe.hovorka;

import che.glucosemonitorbe.domain.CarbsEntry;
import che.glucosemonitorbe.domain.FoodShare;
import che.glucosemonitorbe.domain.RescueCarbProfile;
import che.glucosemonitorbe.dto.PredictionPointDTO;
import che.glucosemonitorbe.dto.RapidInsulinIobParameters;
import che.glucosemonitorbe.hovorka.learning.PredictionResidualProvider;
import che.glucosemonitorbe.service.UserInsulinPreferencesService;
import che.glucosemonitorbe.service.UserSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/** The person-wide absorption time scale on {@link HovorkaParameters} reaches the Gamma kernel only. */
@ExtendWith(MockitoExtension.class)
class GammaAbsorptionScaleTest {

    @Mock HovorkaParameterService paramService;
    @Mock UserInsulinPreferencesService insulinPrefsService;
    @Mock UserSettingsService userSettingsService;

    private HovorkaGlucosePredictionService service;

    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 20, 13, 0);

    @BeforeEach
    void setUp() {
        DallaManGutModel gut = new DallaManGutModel();
        service = new HovorkaGlucosePredictionService(paramService, new HovorkaOdeSolver(gut),
                new BasalInsulinResolver(), insulinPrefsService, gut, userSettingsService,
                PredictionResidualProvider.NONE);
        service.setGammaAbsorptionEnabled(true);
        lenient().when(insulinPrefsService.getRapidIobParameters(any()))
                .thenReturn(new RapidInsulinIobParameters(4.5, 55.0));
    }

    private static HovorkaParameters params10Arg() {
        double w = 70.0, vG = HovorkaParameters.VG_PER_KG * w, f01 = HovorkaParameters.F01_PER_KG * w;
        return new HovorkaParameters(vG, f01, f01, HovorkaParameters.EGP0_PER_KG * w,
                HovorkaParameters.K12_POP, HovorkaParameters.K21_POP, 45.0 / 1.68, 1.0, 2.2, w);
    }

    private List<PredictionPointDTO> path(HovorkaParameters p, CarbsEntry meal) {
        return service.buildPredictionPath(p, 6.0, NOW, List.of(meal), List.of(), List.of(), USER, 300);
    }

    private List<PredictionPointDTO> path(HovorkaParameters p) {
        return path(p, meal());
    }

    private static CarbsEntry meal() {
        return CarbsEntry.builder().timestamp(NOW).carbs(50.0).estimatedGi(70.0).build();
    }

    private static long minuteOfMax(List<PredictionPointDTO> path) {
        PredictionPointDTO best = path.get(0);
        for (PredictionPointDTO p : path) {
            if (p.getPredictedGlucose() > best.getPredictedGlucose()) best = p;
        }
        return Duration.between(NOW, best.getTimestamp()).toMinutes();
    }

    @Test
    void scaleOneIsBitIdentical() {
        assertThat(path(params10Arg())).usingRecursiveComparison()
                .isEqualTo(path(params10Arg().withAbsorptionTimeScale(1.0)));
    }

    @Test
    void slowerScalePeaksLater() {
        assertThat(minuteOfMax(path(params10Arg().withAbsorptionTimeScale(1.5))))
                .isGreaterThan(minuteOfMax(path(params10Arg())));
    }

    @Test
    void dallaManIgnoresTheScale() {
        service.setGammaAbsorptionEnabled(false);
        assertThat(path(params10Arg().withAbsorptionTimeScale(1.5))).usingRecursiveComparison()
                .isEqualTo(path(params10Arg()));
    }

    @Test
    void rescueEntryIgnoresTheScale() {
        CarbsEntry rescue = CarbsEntry.builder().timestamp(NOW).carbs(15.0).estimatedGi(100.0).build();
        rescue.setAbsorptionMode(RescueCarbProfile.ABSORPTION_MODE);
        assertThat(path(params10Arg().withAbsorptionTimeScale(1.5), rescue)).usingRecursiveComparison()
                .isEqualTo(path(params10Arg(), rescue));
    }

    private static CarbsEntry mealWith(Double speed, Double strength) {
        CarbsEntry e = meal();
        e.setFoodShares(List.of(new FoodShare("7", 50.0)));
        e.setFoodSpeedScale(speed);
        e.setFoodStrengthScale(strength);
        return e;
    }

    private static double rise(List<PredictionPointDTO> path) {
        double max = path.get(0).getPredictedGlucose();
        for (PredictionPointDTO p : path) max = Math.max(max, p.getPredictedGlucose());
        return max - path.get(0).getPredictedGlucose();
    }

    @Test
    void nullFoodScalesAreBitIdentical() {
        assertThat(path(params10Arg(), mealWith(null, null))).usingRecursiveComparison()
                .isEqualTo(path(params10Arg(), meal()));
    }

    @Test
    void foodStrengthScalesTheRise() {
        double base = rise(path(params10Arg(), meal()));
        double strong = rise(path(params10Arg(), mealWith(null, 1.4)));
        assertThat(strong / base).isBetween(1.4 * 0.95, 1.4 * 1.05);
    }

    @Test
    void productOfTwinAndFoodSpeedIsClamped() {
        assertThat(path(params10Arg().withAbsorptionTimeScale(2.0), mealWith(1.5, null)))
                .usingRecursiveComparison()
                .isEqualTo(path(params10Arg().withAbsorptionTimeScale(2.0), meal()));
    }

    @Test
    void dallaManIgnoresFoodScales() {
        service.setGammaAbsorptionEnabled(false);
        assertThat(path(params10Arg(), mealWith(1.5, 1.4))).usingRecursiveComparison()
                .isEqualTo(path(params10Arg(), meal()));
    }
}
