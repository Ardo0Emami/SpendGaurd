package ai.spendguard;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

/** 03 section 17: cycles, access to internal types and undeclared dependencies fail the build. */
class ModularityTests {

    private static final ApplicationModules MODULES = ApplicationModules.of(SpendGuardApplication.class);

    @Test
    void verifiesModules() {
        MODULES.verify();
    }

    @Test
    void containsTheElevenDesignedModules() {
        org.assertj.core.api.Assertions.assertThat(MODULES.stream().map(m -> m.getName()))
                .containsExactlyInAnyOrder("platform", "identity", "policy", "expense", "assessment", "review",
                        "explanation", "modelregistry", "monitoring", "audit", "shared");
    }
}
