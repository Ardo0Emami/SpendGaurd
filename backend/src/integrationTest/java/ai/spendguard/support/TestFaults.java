package ai.spendguard.support;

import ai.spendguard.shared.fault.FaultInjector;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Armed {@link FaultInjector} (07 section 9.3): throws once at the armed named point, then disarms itself. */
@TestConfiguration
public class TestFaults {

    public static final class Armed implements FaultInjector {
        private volatile String armed;

        public void arm(String point) {
            this.armed = point;
        }

        public void disarm() {
            this.armed = null;
        }

        @Override
        public void hit(String point) {
            if (point.equals(armed)) {
                armed = null;
                throw new IllegalStateException("fault injected at " + point);
            }
        }
    }

    @Bean
    @Primary
    Armed armedFaults() {
        return new Armed();
    }
}
