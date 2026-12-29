package che.glucosemonitorbe.service;

import che.glucosemonitorbe.coefficients.TwinScaleReset;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A guard that lets every fit be written, for calibration tests. */
final class TwinScaleResets {

    static TwinScaleReset passing() {
        TwinScaleReset reset = mock(TwinScaleReset.class);
        when(reset.writeIfCurrent(any(), any(), any())).thenAnswer(i -> {
            i.<Runnable>getArgument(2).run();
            return true;
        });
        return reset;
    }
}
