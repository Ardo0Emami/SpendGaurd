package ai.spendguard.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.spendguard.shared.config.SpendGuardProperties;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class SpendGuardPropertiesTest {

    private static SpendGuardProperties bind(Map<String, String> overrides) {
        return new Binder(new MapConfigurationPropertySource(overrides)).bindOrCreate("spendguard", SpendGuardProperties.class);
    }

    @Test
    void defaultsMatchDesign() {
        SpendGuardProperties p = bind(Map.of());
        assertThat(p.outbox().batchSize()).isEqualTo(10);
        assertThat(p.outbox().lease()).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.ml().readTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(p.llm().providerBudget()).isEqualTo(Duration.ofSeconds(28));
        assertThat(p.explanation().deadline()).isEqualTo(Duration.ofSeconds(35));
        assertThat(p.db().queryTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(p.llm().provider()).isEqualTo("fake");
        p.validateTimeouts();
    }

    @Test
    void timeoutOrderingIsEnforced() {
        assertThatThrownBy(() -> bind(Map.of("spendguard.explanation.deadline", "PT20S")).validateTimeouts())
                .hasMessageContaining("deadline");
        assertThatThrownBy(() -> bind(Map.of("spendguard.llm.provider-budget", "PT10S")).validateTimeouts())
                .hasMessageContaining("provider-budget");
        assertThatThrownBy(() -> bind(Map.of("spendguard.outbox.lease", "PT15S")).validateTimeouts())
                .hasMessageContaining("lease");
    }
}
