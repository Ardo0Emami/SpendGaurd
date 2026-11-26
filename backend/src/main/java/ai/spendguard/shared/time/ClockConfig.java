package ai.spendguard.shared.time;

import ai.spendguard.shared.config.SpendGuardProperties;
import java.time.Clock;
import java.time.ZoneId;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The single injectable clock (03 section 15). Only this class may call the system clock. */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock(SpendGuardProperties props) {
        return Clock.system(ZoneId.of(props.clock().zone()));
    }
}
