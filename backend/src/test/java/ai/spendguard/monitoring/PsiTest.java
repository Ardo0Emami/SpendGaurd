package ai.spendguard.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Cross-language check: expected values come from spendguard_features/reference.py (psi) on the same inputs. */
class PsiTest {

    private static final double[] EDGES = {0.0, 1.0, 2.0};
    private static final double[] EXPECTED = {0.25, 0.25, 0.25, 0.25};

    @Test
    void matchesPythonReference() {
        // -1 and 0.0 fall in bin 0 (edge-inclusive upper bound), 0.5 and 1.0 in bin 1, 1.5 x2 in bin 2, 5 x4 in the open outer bin
        double v1 = Psi.psi(EXPECTED, Psi.proportions(EDGES, List.of(-1.0, 0.0, 0.5, 1.0, 1.5, 1.5, 5.0, 5.0, 5.0, 5.0)));
        assertThat(v1).isCloseTo(0.10397207708399181, within(1e-9));
        double v2 = Psi.psi(EXPECTED, Psi.proportions(EDGES, List.of(0.5, 1.5, 2.5, 5.0)));
        assertThat(v2).isCloseTo(2.1284813175919717, within(1e-9));
    }

    @Test
    void statesFollowTheDocumentedThresholds() {
        assertThat(Psi.state(0.0999)).isEqualTo("STABLE");
        assertThat(Psi.state(0.10)).isEqualTo("MODERATE_SHIFT");
        assertThat(Psi.state(0.25)).isEqualTo("MODERATE_SHIFT");
        assertThat(Psi.state(0.2501)).isEqualTo("SIGNIFICANT_SHIFT");
    }
}
