package ai.spendguard.explanation;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.explanation.core.PromptBuilder;
import ai.spendguard.explanation.core.SnapshotBuilder;
import ai.spendguard.explanation.gate.OutputValidator;
import ai.spendguard.explanation.provider.ClaudeExplanationProvider;
import ai.spendguard.explanation.provider.ExplanationProvider.ProviderResult;
import ai.spendguard.explanation.provider.SdkClaudeTransport;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

class ClaudeAdapterTest {

    @Test
    void requestShapeUsesConfiguredModelAndTheSubmitTool() {
        var snap = new SnapshotBuilder().build(TestEvidence.hotel().build());
        var req = new PromptBuilder().build(snap, Duration.ofSeconds(35));
        var params = new SdkClaudeTransport(() -> "k", "claude-sonnet-5-5", false).params(req);
        assertThat(params.model().asString()).isEqualTo("claude-sonnet-5-5");
        assertThat(params.tools().orElseThrow()).hasSize(1);
        assertThat(params.tools().orElseThrow().get(0).tool().orElseThrow().name()).isEqualTo("submit_explanation");
        assertThat(params.toolChoice().orElseThrow().isAuto()).isTrue(); // forced tool use is rejected by claude-sonnet-5-5
        var forced = new SdkClaudeTransport(() -> "k", "claude-3-x", true).params(req);
        assertThat(forced.toolChoice().orElseThrow().isTool()).isTrue();
        assertThat(params.maxTokens()).isEqualTo(PromptBuilder.MAX_TOKENS);
    }

    @Test
    void noKeyMeansNoCredentials() {
        assertThat(new SdkClaudeTransport(() -> null, "m", false).hasCredentials()).isFalse();
        assertThat(new SdkClaudeTransport(() -> " ", "m", false).hasCredentials()).isFalse();
    }

    /** Live call: skipped (not passed) unless ANTHROPIC_API_KEY is set. Non-deterministic; a WITHHELD result is the gate working. */
    @Test
    @Tag("live-llm")
    @EnabledIfEnvironmentVariable(named = "ANTHROPIC_API_KEY", matches = ".+")
    void liveClaudeProducesAnOutputThatTheGateCanJudge() throws Exception {
        var snap = new SnapshotBuilder().build(TestEvidence.hotel().build());
        var transport = new SdkClaudeTransport(() -> System.getenv("ANTHROPIC_API_KEY"), "claude-sonnet-5-5", false);
        var provider = ClaudeExplanationProvider.create("claude-sonnet-5-5", transport, Duration.ofSeconds(12), Duration.ofSeconds(28), 2,
                Duration.ofSeconds(1), Clock.systemUTC());
        ProviderResult r = provider.generate(new PromptBuilder().build(snap, Duration.ofSeconds(35)));
        assertThat(r.toolInputJson()).as("a tool call was made").isNotNull();
        var report = new OutputValidator().validate(snap, r.toolInputJson(), r.stopReason());
        System.out.println("live-llm model=" + r.modelId() + " passed=" + report.passed() + " reasons=" + report.reasons() + " tokens="
                + r.inputTokens() + "/" + r.outputTokens() + " latencyMs=" + r.latencyMs());
    }
}
