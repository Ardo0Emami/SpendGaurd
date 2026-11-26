package ai.spendguard.explanation;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.support.ApiClient.Response;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "spendguard.llm.provider=disabled")
class ExplanationDisabledIT extends ExplanationItBase {

    @Test
    void disabledProviderIsUnavailableAndTheDeterministicSummaryStillWorks() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        assertThat(r.json("status")).isEqualTo("UNAVAILABLE");
        assertThat(r.node("reasons").toString()).isEqualTo("[\"PROVIDER_DISABLED\"]");
        assertThat(r.node("findings").isNull()).isTrue();
        assertThat(fake.calls()).isZero();
        assertThat(reviewerClient.get(summaryPath(e.expenseId(), 1)).node("items")).isNotEmpty();
    }
}
