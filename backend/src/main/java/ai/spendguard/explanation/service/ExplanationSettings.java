package ai.spendguard.explanation.service;

import ai.spendguard.explanation.provider.FakeExplanationProvider;
import jakarta.validation.constraints.Min;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code spendguard.explanation.*} beyond the deadline (that lives in SpendGuardProperties). The provider itself is selected by
 * {@code spendguard.llm.provider} (fake | claude | disabled, default fake); timeouts and attempts by {@code spendguard.llm.*} (03 16.1).
 */
@ConfigurationProperties("spendguard.explanation")
public record ExplanationSettings(@DefaultValue Claude claude, @DefaultValue Fake fake, @DefaultValue Limits limits) {

    /** {@code allowedTenantSlugs}: tenants whose synthetic data may leave for the provider (R15, AC-09.9). */
    public record Claude(@DefaultValue("claude-sonnet-5-5") String model,
                         @DefaultValue({"maple", "demo"}) List<String> allowedTenantSlugs,
                         @DefaultValue("false") boolean forceToolChoice) {}

    public record Fake(@DefaultValue("NONE") FakeExplanationProvider.Mode mode) {}

    public record Limits(@DefaultValue("5") @Min(1) int userPerMinute,
                         @DefaultValue("20") @Min(1) int tenantPerMinute,
                         @DefaultValue("4") @Min(1) int concurrency,
                         @DefaultValue("PT2S") Duration concurrencyWait,
                         @DefaultValue("200000") @Min(1) long dailyTokenBudget) {}
}
