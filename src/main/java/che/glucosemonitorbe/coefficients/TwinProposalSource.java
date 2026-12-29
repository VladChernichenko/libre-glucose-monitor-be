package che.glucosemonitorbe.coefficients;

import che.glucosemonitorbe.config.FeatureToggleConfig;
import che.glucosemonitorbe.domain.MealWindow;
import che.glucosemonitorbe.dto.UserSettingsDTO;
import che.glucosemonitorbe.entity.TwinWindowScale;
import che.glucosemonitorbe.entity.UserDigitalTwin;
import che.glucosemonitorbe.hovorka.AbsorptionModel;
import che.glucosemonitorbe.hovorka.learning.WindowScaleFitter;
import che.glucosemonitorbe.repository.TwinWindowScaleRepository;
import che.glucosemonitorbe.repository.UserDigitalTwinRepository;
import che.glucosemonitorbe.service.IsfMealWindowSuggestionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * ISF and carb-ratio proposals from the digital twin: a window's own scale from the last nightly fit,
 * else the day-wide one, converted with {@link TwinConversion}. A day-wide scale is used only when the
 * windows of that fit hold {@link WindowScaleFitter#MIN_EVENTS} distinct reliable events of its kind
 * between them: the day-wide fit itself asks for none.
 */
@Component
@RequiredArgsConstructor
public class TwinProposalSource {

    /**
     * @param isf          the proposed ISF; null when there is no ISF data for the window
     * @param gramsPerUnit the proposed ratio; null without carb data or a current coefficient
     * @param csf          the coefficient behind {@code gramsPerUnit}; null together with it
     * @param isfEvents    distinct reliable corrections in the window, whether or not it has its own scale
     * @param agEvents     as {@code isfEvents}, for the carb scale
     */
    public record TwinProposal(Double isf, Double gramsPerUnit, Double csf, int isfEvents, int agEvents) {}

    /** The base ISF of a user who has set none, as in {@link IsfMealWindowSuggestionService}. */
    private static final double DEFAULT_ISF = 2.2;

    private final UserDigitalTwinRepository twinRepository;
    private final TwinWindowScaleRepository windowScaleRepository;
    private final FeatureToggleConfig featureToggleConfig;

    /**
     * Empty when the flag is off or unmet, or the twin is not applied to the forecast; otherwise the
     * windows with something to propose (possibly none).
     */
    public Optional<Map<MealWindow, TwinProposal>> propose(UUID userId, UserSettingsDTO settings) {
        if (!featureToggleConfig.isTwinProposalsEnabled()) return Optional.empty();
        return twinRepository.findByUserId(userId).filter(this::isApplied).map(t -> proposals(t, settings));
    }

    /**
     * Whether an applied twin is only waiting for its refit after {@link TwinScaleReset} neutralised it:
     * dose scales at 1 and no rows of its fit. A fit always stores a row for every window.
     */
    public boolean isAwaitingRefit(UUID userId) {
        if (!featureToggleConfig.isTwinProposalsEnabled()) return false;
        return twinRepository.findByUserId(userId).filter(this::isApplied)
                .filter(t -> isNeutral(t.getIsfScale()) && isNeutral(t.getAgScale()))
                .filter(t -> rowsOfFit(t).isEmpty()).isPresent();
    }

    private static boolean isNeutral(Double scale) {
        return scale != null && scale == 1.0;
    }

    /** Without the rows of an earlier fit, which were made against other day-wide scales. */
    private Map<MealWindow, TwinWindowScale> rowsOfFit(UserDigitalTwin twin) {
        return windowScaleRepository.findByUserId(twin.getUserId()).stream()
                .filter(r -> twin.getFittedAt().isEqual(r.getFittedAt()))
                .collect(Collectors.toMap(TwinWindowScale::getMealWindow, Function.identity()));
    }

    /** As {@code DigitalTwinService.activeScales}: applied, and fitted under the current absorption model. */
    private boolean isApplied(UserDigitalTwin twin) {
        return Boolean.TRUE.equals(twin.getApplied()) && twin.getFittedAt() != null
                && AbsorptionModel.parse(twin.getAbsorptionModel())
                == AbsorptionModel.of(featureToggleConfig.isGammaAbsorptionEnabled());
    }

    private Map<MealWindow, TwinProposal> proposals(UserDigitalTwin twin, UserSettingsDTO settings) {
        Map<MealWindow, TwinWindowScale> rows = rowsOfFit(twin);
        // Each event falls in one window, so the windows' counts add up to the day's.
        Double dayIsf = dayWide(twin.getIsfScale(), rows.values().stream().mapToInt(TwinWindowScale::getIsfEvents).sum());
        Double dayAg = dayWide(twin.getAgScale(), rows.values().stream().mapToInt(TwinWindowScale::getAgEvents).sum());
        Map<MealWindow, TwinProposal> out = new EnumMap<>(MealWindow.class);
        for (MealWindow w : MealWindow.values()) {
            TwinWindowScale row = rows.get(w);
            Double isfScale = row != null && row.getIsfScale() != null ? row.getIsfScale() : dayIsf;
            Double agScale = row != null && row.getAgScale() != null ? row.getAgScale() : dayAg;
            if (isfScale == null && agScale == null) continue;
            TwinConversion.Converted c = TwinConversion.convert(currentIsf(settings, w), settings.getCsf(w),
                    isfScale == null ? 1.0 : isfScale, agScale == null ? 1.0 : agScale,
                    IsfMealWindowSuggestionService.ISF_STEP_CAP);
            Double isf = isfScale == null ? null : c.isf();
            Double ratio = agScale == null ? null : c.gramsPerUnit();
            if (isf == null && ratio == null) continue;
            out.put(w, new TwinProposal(isf, ratio, ratio == null ? null : c.csf(),
                    row == null ? 0 : row.getIsfEvents(), row == null ? 0 : row.getAgEvents()));
        }
        return out;
    }

    /** Null without enough events, or at exactly 1.0, which is what the fit leaves without data. */
    private static Double dayWide(Double scale, int events) {
        return events < WindowScaleFitter.MIN_EVENTS || scale == null || scale == 1.0 ? null : scale;
    }

    private static double currentIsf(UserSettingsDTO settings, MealWindow w) {
        Double override = settings.getWindowIsf(w);
        if (override != null && override > 0) return override;
        Double base = settings.getIsf();
        return base != null && base > 0 ? base : DEFAULT_ISF;
    }
}
