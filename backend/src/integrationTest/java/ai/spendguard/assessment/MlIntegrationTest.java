package ai.spendguard.assessment;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Base of the stub-backed ML suites: the application talks to a programmable {@link MlStub} instead of the Python service. */
public abstract class MlIntegrationTest extends MlTestSupport {

    public static final MlStub STUB = new MlStub();
    public static final String TOKEN = "test-ml-token";

    @DynamicPropertySource
    static void mlProps(DynamicPropertyRegistry r) {
        r.add("spendguard.ml.base-url", STUB::baseUrl);
        r.add("spendguard.ml.service-token", () -> TOKEN);
        r.add("spendguard.ml.read-timeout", () -> "PT1S");
        r.add("spendguard.ml.connect-timeout", () -> "PT1S");
        r.add("spendguard.outbox.backoff-base", () -> "PT0S");
        r.add("spendguard.outbox.max-attempts", () -> "3");
    }

    @BeforeEach
    void resetStub() {
        STUB.reset(r -> MlStub.problem(500, "INTERNAL_ERROR"));
    }
}
