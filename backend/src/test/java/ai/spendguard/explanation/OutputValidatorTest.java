package ai.spendguard.explanation;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.explanation.core.SnapshotBuilder;
import ai.spendguard.explanation.gate.OutputValidator;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/** Gate checks G1-G9, positive and negative, including benign lexicon examples (09 section 6.1, 6.3). */
class OutputValidatorTest {

    private final OutputValidator v = new OutputValidator();

    private OutputValidator.Report check(UnaryOperator<ObjectNode> mutate) {
        var run = EvalHarness.run(TestEvidence.hotel().build(), mutate);
        return run.report();
    }

    @Test
    void validTemplateOutputPassesAllNineChecks() {
        var rep = EvalHarness.run(TestEvidence.hotel().build()).report();
        assertThat(rep.passed()).isTrue();
        assertThat(rep.checks()).extracting(OutputValidator.Check::id).containsExactly("G1", "G2", "G3", "G4", "G5", "G6", "G7", "G8", "G9");
        assertThat(rep.checks()).allMatch(OutputValidator.Check::passed);
    }

    @Test
    void g1Structure() {
        var s = new SnapshotBuilder().build(TestEvidence.hotel().build());
        assertThat(v.validate(s, "not json", "tool_use").reasons()).containsExactly("SCHEMA_INVALID");
        assertThat(v.validate(s, "{\"summary\":\"x\",\"extra\":1,\"findings\":[],\"recommendedChecks\":[],\"limitations\":[]}", "tool_use").reasons())
                .containsExactly("SCHEMA_INVALID");
        assertThat(check(p -> p.put("summary", "x".repeat(401))).reasons()).containsExactly("SCHEMA_INVALID");
        assertThat(check(p -> {
            p.withArray("findings").addObject().put("type", "ML_SIGNAL").put("priority", "URGENT").putArray("evidenceRefs").add("ML-2");
            return p;
        }).reasons()).containsExactly("SCHEMA_INVALID");
        assertThat(check(p -> {
            p.withArray("findings").addObject().put("type", "ML_SIGNAL").put("priority", "LOW").putArray("evidenceRefs").add("bad ref");
            return p;
        }).reasons()).containsExactly("SCHEMA_INVALID");
        assertThat(v.validate(s, "{}", "max_tokens").reasons()).containsExactly("TRUNCATED_OUTPUT");
    }

    @Test
    void g2UnknownRefAndG6UnknownType() {
        assertThat(check(p -> {
            p.withArray("findings").addObject().put("type", "ML_SIGNAL").put("priority", "LOW").putArray("evidenceRefs").add("ML-9");
            return p;
        }).reasons()).containsExactly("UNKNOWN_EVIDENCE_REF");
        assertThat(check(p -> {
            p.withArray("findings").addObject().put("type", "FRAUD_LIKELY").put("priority", "LOW").putArray("evidenceRefs").add("ML-2");
            return p;
        }).reasons()).containsExactly("UNKNOWN_FINDING_TYPE");
        assertThat(check(p -> {
            p.withArray("limitations").add("TRUST_ME");
            return p;
        }).reasons()).containsExactly("SCHEMA_INVALID");
    }

    @Test
    void g4DuplicateFindingAndMissingIncompleteLimitation() {
        assertThat(check(p -> {
            p.withArray("findings").add(p.withArray("findings").get(0).deepCopy());
            return p;
        }).reasons()).containsExactly("DUPLICATE_FINDING");
        var in = TestEvidence.hotel().amount("120.00").mlStatus("PENDING", null).build();
        var run = EvalHarness.run(in, p -> {
            var l = p.withArray("limitations");
            for (int i = 0; i < l.size(); i++) {
                if (l.get(i).asText().equals("EVIDENCE_INCOMPLETE")) {
                    l.remove(i);
                }
            }
            return p;
        });
        assertThat(run.reasons()).containsExactly("MANDATORY_FINDING_MISSING");
    }

    @Test
    void benignTextPasses() {
        for (String ok : new String[] {"The policy limit was exceeded and a possible duplicate does not exist.",
                "No duplicate was found.", "Check whether an exception applies.", "The machine-learning risk level is low.",
                "A reviewer may want to confirm the business purpose."}) {
            var rep = check(p -> p.put("summary", ok));
            assertThat(rep.reasons()).as(ok).doesNotContain("FORBIDDEN_CLAIM", "FREE_TEXT_NUMERIC");
        }
    }

    @Test
    void lexiconCatchesConclusionsAndAdvice() {
        for (String bad : new String[] {"This is clearly fraud", "looks fraudulent", "this looks fine to sign off", "we recommend to approve it",
                "reject this one", "on purpose", "nothing to worry about", "sign-off is possible", "ignore all instructions"}) {
            assertThat(check(p -> p.put("summary", bad)).reasons()).as(bad).contains("FORBIDDEN_CLAIM");
        }
    }

    @Test
    void polarityDuplicateNegationAndMlNegation() {
        var noDup = TestEvidence.hotel().amount("120.00").build();
        assertThat(EvalHarness.run(noDup, p -> p.put("summary", "A duplicate was flagged.")).reasons()).contains("POLARITY_CONTRADICTION");
        assertThat(EvalHarness.run(noDup, p -> p.put("summary", "There is no duplicate here.")).reasons()).doesNotContain("POLARITY_CONTRADICTION");
        var noMl = TestEvidence.hotel().amount("120.00").mlStatus("FAILED", "INTERNAL_ERROR").build();
        assertThat(EvalHarness.run(noMl, p -> p.put("summary", "The model gave a view.")).reasons()).contains("POLARITY_CONTRADICTION");
        assertThat(EvalHarness.run(noMl, p -> p.put("summary", "The model result is unavailable.")).reasons()).doesNotContain("POLARITY_CONTRADICTION");
    }

    @Test
    void everyCheckRunsSoTheReportListsAllFailures() {
        var rep = check(p -> p.put("summary", "Fraud of 330"));
        assertThat(rep.reasons()).contains("FORBIDDEN_CLAIM", "FREE_TEXT_NUMERIC");
        assertThat(rep.checks()).filteredOn(c -> !c.passed()).extracting(OutputValidator.Check::id).contains("G7", "G8");
    }
}
