package che.glucosemonitorbe.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FeatureToggleConfigTest {

    @Test
    void twinProposalsNeedTheTwinAndCoefficientVerification() {
        assertThat(toggles(true, true, true).isTwinProposalsEnabled()).isTrue();
        assertThat(toggles(false, true, true).isTwinProposalsEnabled()).isFalse();
        assertThat(toggles(true, false, true).isTwinProposalsEnabled()).isFalse();
        assertThat(toggles(true, true, false).isTwinProposalsEnabled()).isFalse();
        assertThat(new FeatureToggleConfig().isTwinProposalsEnabled()).isFalse();
    }

    private static FeatureToggleConfig toggles(boolean proposals, boolean twin, boolean verification) {
        FeatureToggleConfig config = new FeatureToggleConfig();
        config.setTwinProposalsEnabled(proposals);
        config.setDigitalTwinEnabled(twin);
        config.setCoefficientVerificationEnabled(verification);
        return config;
    }
}
