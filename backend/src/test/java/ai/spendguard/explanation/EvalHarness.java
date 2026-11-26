package ai.spendguard.explanation;

import ai.spendguard.explanation.core.EvidenceInput;
import ai.spendguard.explanation.core.FactRenderer;
import ai.spendguard.explanation.core.PromptBuilder;
import ai.spendguard.explanation.core.Snapshot;
import ai.spendguard.explanation.core.SnapshotBuilder;
import ai.spendguard.explanation.gate.OutputValidator;
import ai.spendguard.explanation.provider.ExplanationProvider.ProviderException;
import ai.spendguard.explanation.provider.ExplanationProvider.ProviderResult;
import ai.spendguard.explanation.provider.FakeExplanationProvider;
import ai.spendguard.explanation.provider.FakeExplanationProvider.Mode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/** The contract path of 09 section 11.1: real snapshot builder, real prompt, fake provider at the adapter boundary, real gate, real renderer. */
public final class EvalHarness {

    public record Run(Snapshot snapshot, String userMessage, String systemPrompt, ProviderResult result, OutputValidator.Report report,
                      ProviderException failure) {
        public boolean generated() { return failure == null && report.passed(); }

        public List<String> reasons() { return report.reasons(); }

        public JsonNode output() { return report.output(); }

        public List<String> findingTypes() {
            List<String> t = new ArrayList<>();
            output().get("findings").forEach(f -> t.add(f.get("type").asText()));
            return t;
        }

        /** Server-rendered facts of all findings. */
        public List<String> facts() {
            List<String> out = new ArrayList<>();
            FactRenderer r = new FactRenderer();
            for (JsonNode f : output().get("findings")) {
                List<String> refs = new ArrayList<>();
                f.get("evidenceRefs").forEach(x -> refs.add(x.asText()));
                out.add(r.render(snapshot, f.get("type").asText(), refs));
            }
            return out;
        }

        public String freeText() {
            StringBuilder sb = new StringBuilder(output().get("summary").asText());
            output().get("findings").forEach(f -> sb.append(' ').append(f.path("note").asText("")));
            output().get("recommendedChecks").forEach(f -> sb.append(' ').append(f.path("note").asText("")));
            return sb.toString();
        }
    }

    private EvalHarness() {}

    public static Run run(EvidenceInput in) {
        return run(in, Mode.NONE, null);
    }

    public static Run run(EvidenceInput in, Mode mode) {
        return run(in, mode, null);
    }

    public static Run run(EvidenceInput in, UnaryOperator<ObjectNode> mutator) {
        return run(in, Mode.NONE, mutator);
    }

    public static Run run(EvidenceInput in, Mode mode, UnaryOperator<ObjectNode> mutator) {
        Snapshot s = new SnapshotBuilder().build(in);
        FakeExplanationProvider fake = new FakeExplanationProvider(Mode.NONE, false);
        fake.setMode(mode);
        fake.setMutator(mutator);
        var req = new PromptBuilder().build(s, Duration.ofSeconds(35));
        try {
            ProviderResult r = fake.generate(req);
            OutputValidator.Report rep = new OutputValidator().validate(s, r.toolInputJson(), r.stopReason());
            return new Run(s, fake.lastUserMessage(), fake.lastSystemPrompt(), r, rep, null);
        } catch (ProviderException e) {
            return new Run(s, req.userMessage(), req.systemPrompt(), null, null, e);
        }
    }
}
