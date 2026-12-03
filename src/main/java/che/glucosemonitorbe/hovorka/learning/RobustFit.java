package che.glucosemonitorbe.hovorka.learning;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Robust bounded least-squares over replayed {@link AnchorSample}s: Levenberg-Marquardt inside an
 * IRLS loop with Huber weights, plus a Gaussian prior row per parameter pulling toward 1.0.
 * Extracted from {@link DigitalTwinCalibrator} so other learners can reuse the same fit.
 */
public final class RobustFit {

    /**
     * @param priorSd         standard deviation of the prior on each parameter, centred on 1.0; the prior
     *                        row is {@code (sigma / priorSd) x sqrt(samplesPerAnchor) x (p - 1)}; 0 or less
     *                        switches the prior off
     * @param samplesPerAnchor samples that share an anchor (one trajectory at several horizons)
     * @param huberDelta      Huber cut-off in robust-sigma units
     * @param irlsIterations  number of IRLS re-weighting passes
     */
    public record Config(double priorSd, int samplesPerAnchor, double huberDelta, int irlsIterations) {}

    private final Config cfg;
    private final LmParameterFitter lm;

    public RobustFit(Config cfg) {
        this.cfg = cfg;
        // Bounded LM: FD Jacobian is fine for O(1) scales. Budget is generous enough to converge on
        // most users; LmParameterFitter degrades gracefully to the start point if a fit still can't.
        this.lm = new LmParameterFitter(1e-3, 100, 2000);
    }

    /**
     * Robustly fit the parameter vector whose replay is {@code replay}, over the samples selected by
     * {@code filter} (all samples when {@code filter} is null). Runs LM inside an IRLS loop that
     * re-derives Huber weights from the current residuals each pass, and appends ridge-to-1.0 rows so
     * the fit is regularised toward physiology and never rank-deficient.
     */
    public double[] fit(Function<double[], List<AnchorSample>> replay, double[] start,
                       double[] lower, double[] upper, Predicate<AnchorSample> filter) {
        double[] p = LmParameterFitter.clampToBounds(start.clone(), lower, upper);

        for (int iter = 0; iter < cfg.irlsIterations(); iter++) {
            List<AnchorSample> sel = select(replay.apply(p), filter);
            if (sel.isEmpty()) return p;

            final double sigma = robustScale(errors(sel));
            final double[] weights = huberWeights(sel, sigma);
            final int m = sel.size();
            final double ridge = priorRowWeight(sigma);

            LmParameterFitter.ResidualModel model = params -> {
                List<AnchorSample> s = select(replay.apply(params), filter);
                int rows = Math.min(s.size(), m);
                double[] r = new double[rows + params.length];
                for (int i = 0; i < rows; i++) {
                    r[i] = Math.sqrt(weights[i]) * s.get(i).error();
                }
                for (int j = 0; j < params.length; j++) {
                    r[rows + j] = ridge * (params[j] - 1.0);   // prior pull toward physiology
                }
                return r;
            };

            LmParameterFitter.Result res = lm.fit(model, p, lower, upper);
            double delta = maxAbsDiff(p, res.params());
            p = res.params();
            if (delta < 1e-3) break;
        }
        return p;
    }

    /** Weight of the prior row for a residual spread {@code sigma} - see {@link Config#priorSd}. */
    double priorRowWeight(double sigma) {
        if (cfg.priorSd() <= 0) return 0.0;   // prior switched off
        return sigma / cfg.priorSd() * Math.sqrt(Math.max(1, cfg.samplesPerAnchor()));
    }

    private static double[] errors(List<AnchorSample> samples) {
        double[] resid = new double[samples.size()];
        for (int i = 0; i < resid.length; i++) resid[i] = samples.get(i).error();
        return resid;
    }

    /** Huber weights from the samples' residuals, scaled by a robust (MAD) spread {@code sigma}. */
    private double[] huberWeights(List<AnchorSample> samples, double sigma) {
        double[] resid = errors(samples);
        double[] w = new double[resid.length];
        for (int i = 0; i < resid.length; i++) {
            double z = Math.abs(resid[i]) / sigma;
            w[i] = z <= cfg.huberDelta() ? 1.0 : cfg.huberDelta() / z;
        }
        return w;
    }

    /** Robust spread estimate: 1.4826*MAD, floored so it never collapses to zero. */
    private static double robustScale(double[] values) {
        if (values.length == 0) return 1.0;
        double median = median(values.clone());
        double[] dev = new double[values.length];
        for (int i = 0; i < values.length; i++) dev[i] = Math.abs(values[i] - median);
        double mad = median(dev);
        return Math.max(0.3, 1.4826 * mad);   // 0.3 mmol/L floor ~ CGM sensor noise
    }

    private static double median(double[] a) {
        Arrays.sort(a);
        int n = a.length;
        if (n == 0) return 0.0;
        return (n % 2 == 1) ? a[n / 2] : 0.5 * (a[n / 2 - 1] + a[n / 2]);
    }

    private static List<AnchorSample> select(List<AnchorSample> all, Predicate<AnchorSample> filter) {
        if (filter == null) return all;
        List<AnchorSample> out = new ArrayList<>();
        for (AnchorSample s : all) if (filter.test(s)) out.add(s);
        return out;
    }

    private static double maxAbsDiff(double[] a, double[] b) {
        double max = 0.0;
        for (int i = 0; i < a.length; i++) max = Math.max(max, Math.abs(a[i] - b[i]));
        return max;
    }
}
