package ai.spendguard.explanation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ai.spendguard.support.ApiClient.Response;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.TestPropertySource;

/** provider=claude: tenant allowlist (R15) and missing credentials; never makes an outbound call. */
@TestPropertySource(properties = "spendguard.llm.provider=claude")
class ExplanationProviderGuardIT extends ExplanationItBase {

    private static final String ALLOWED_SLUG = "claude-ok-" + Long.toHexString(System.nanoTime());

    @DynamicPropertySource
    static void allowlist(DynamicPropertyRegistry r) {
        r.add("spendguard.explanation.claude.allowed-tenant-slugs", () -> ALLOWED_SLUG);
    }

    @Test
    void tenantOutsideTheAllowlistIsUnavailableWithoutACall() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json("status")).isEqualTo("UNAVAILABLE");
        assertThat(r.node("reasons").toString()).isEqualTo("[\"PROVIDER_NOT_PERMITTED_FOR_TENANT\"]");
        assertThat(r.json("provider")).isEqualTo("disabled");
        assertThat(reviewerClient.get(summaryPath(e.expenseId(), 1)).status()).isEqualTo(200);
    }

    @Test
    void allowlistedTenantWithoutApiKeyIsUnavailableMissingCredentials() {
        assumeTrue(System.getenv("ANTHROPIC_API_KEY") == null || System.getenv("ANTHROPIC_API_KEY").isBlank(),
                "a real key is present: this test must never call the provider");
        jdbc.sql("UPDATE tenant SET slug = :s WHERE id = :t").param("s", ALLOWED_SLUG).param("t", tenant.id()).update();
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json("status")).isEqualTo("UNAVAILABLE");
        assertThat(r.node("reasons").toString()).isEqualTo("[\"MISSING_CREDENTIALS\"]");
        assertThat(r.json("provider")).isEqualTo("claude");
    }
}
