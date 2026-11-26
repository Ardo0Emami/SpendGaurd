package ai.spendguard.explanation.service;

import ai.spendguard.explanation.core.Resources;
import ai.spendguard.explanation.provider.ClaudeExplanationProvider;
import ai.spendguard.explanation.provider.DisabledProvider;
import ai.spendguard.explanation.provider.FakeExplanationProvider;
import ai.spendguard.explanation.provider.SdkClaudeTransport;
import ai.spendguard.shared.config.SpendGuardProperties;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Configuration
@EnableConfigurationProperties(ExplanationSettings.class)
class ExplanationConfig {

    private static final Logger LOG = LoggerFactory.getLogger(ExplanationConfig.class);

    @Bean
    FakeExplanationProvider fakeExplanationProvider(ExplanationSettings s, Environment env) {
        return new FakeExplanationProvider(s.fake().mode(), env.acceptsProfiles(Profiles.of("prod")));
    }

    @Bean
    DisabledProvider disabledProvider() {
        return new DisabledProvider();
    }

    /** The API key is read from the environment on every call (never logged, never stored); a missing key is UNAVAILABLE, not a startup error. */
    @Bean
    ClaudeExplanationProvider claudeExplanationProvider(ExplanationSettings s, SpendGuardProperties props, Environment env, Clock clock) {
        String model = props.llm().model() != null && !props.llm().model().isBlank() ? props.llm().model() : s.claude().model();
        SdkClaudeTransport transport = new SdkClaudeTransport(() -> {
            String k = env.getProperty("ANTHROPIC_API_KEY");
            return k != null && !k.isBlank() ? k : props.llm().apiKey();
        }, model, s.claude().forceToolChoice());
        LOG.info("explanation prompt={} promptSha256={} templates={} provider={}", Resources.PROMPT_VERSION, Resources.get().sha256(),
                Resources.TEMPLATE_VERSION, props.llm().provider());
        return ClaudeExplanationProvider.create(model, transport, props.llm().attemptTimeout(), props.llm().providerBudget(),
                props.llm().maxAttempts(), props.llm().backoff(), clock);
    }
}
