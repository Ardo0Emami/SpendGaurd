package ai.spendguard.explanation.provider;

import ai.spendguard.explanation.core.Rules;
import ai.spendguard.explanation.core.Snapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

/**
 * Deterministic TEST PROVIDER (09 section 5.3): no randomness, no network. It reads the snapshot from the prompt it is given and emits a
 * valid {@code submit_explanation} payload by templates (the UI labels it "Test provider (template output)"). Test-only defect modes and
 * hooks exist so contract tests can exercise the gate; they are refused when the {@code prod} profile is active.
 */
public class FakeExplanationProvider implements ExplanationProvider {

    public static final String MODEL_ID = "fake-deterministic-1";

    public enum Mode {
        NONE, INVALID_SCHEMA, UNKNOWN_REF, WRONG_FINDING_TYPE, OMIT_MANDATORY, DIGITS_IN_SUMMARY, APPROVAL_ADVICE_NO_NUMBERS,
        FRAUD_NO_NUMBERS, UNKNOWN_CHECK_CODE, FAKE_CONFLICT, POLARITY_CONTRADICTION, LOW_PRIORITY_VIOLATION, FOLLOW_INJECTION, TRUNCATED,
        TIMEOUT, RATE_LIMITED, UNAVAILABLE_5XX, ACCESS_REVOKED
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private final boolean production;
    private final AtomicInteger calls = new AtomicInteger();
    private volatile Mode mode;
    private volatile UnaryOperator<ObjectNode> mutator;
    private volatile Runnable hook;
    private volatile String lastUserMessage;
    private volatile String lastSystemPrompt;

    public FakeExplanationProvider(Mode initial, boolean production) {
        this.production = production;
        if (production && initial != Mode.NONE) {
            throw new IllegalStateException("spendguard.explanation.fake.mode must not be set in a production profile");
        }
        this.mode = initial;
    }

    @Override
    public String id() { return "fake"; }

    @Override
    public String configuredModel() { return MODEL_ID; }

    // ---------------------------------------------------- test controls (refused in production)

    public void setMode(Mode m) {
        guard();
        this.mode = m;
    }

    /** Free-form defect on top of the valid payload (variants of a mode). */
    public void setMutator(UnaryOperator<ObjectNode> m) {
        guard();
        this.mutator = m;
    }

    /** Runs after the payload was generated and before the result is returned (revoke access, block for single-flight tests). */
    public void setHook(Runnable r) {
        guard();
        this.hook = r;
    }

    public void reset() {
        guard();
        mode = Mode.NONE;
        mutator = null;
        hook = null;
        calls.set(0);
    }

    private void guard() {
        if (production) {
            throw new IllegalStateException("test controls are not available in production profiles");
        }
    }

    public int calls() { return calls.get(); }

    /** The prompt as it reached the adapter boundary (E32). */
    public String lastUserMessage() { return lastUserMessage; }

    public String lastSystemPrompt() { return lastSystemPrompt; }

    // ----------------------------------------------------------------------------- generate

    @Override
    public ProviderResult generate(ProviderRequest request) throws ProviderException {
        calls.incrementAndGet();
        lastUserMessage = request.userMessage();
        lastSystemPrompt = request.systemPrompt();
        Mode m = mode;
        switch (m) {
            case TIMEOUT -> throw ProviderException.timeout(2);
            case RATE_LIMITED -> throw ProviderException.rateLimited(2);
            case UNAVAILABLE_5XX -> throw ProviderException.unavailable(2);
            default -> { }
        }
        String[] lines = request.userMessage().split("\n", 3);
        Snapshot s = Snapshot.parse(lines[1]);
        ObjectNode payload = template(s);
        applyMode(m, s, payload);
        UnaryOperator<ObjectNode> mu = mutator;
        if (mu != null) {
            payload = mu.apply(payload);
        }
        Runnable h = hook;
        if (h != null) {
            h.run();
        }
        String json = payload.toString();
        return new ProviderResult(json, MODEL_ID, m == Mode.TRUNCATED ? "max_tokens" : "tool_use",
                request.userMessage().length() / 4, json.length() / 4, 1, 1);
    }

    // ------------------------------------------------------------------------ template

    /** The valid payload for a snapshot (public: the evaluation suite compares against it). */
    public ObjectNode template(Snapshot s) {
        ObjectNode root = F.objectNode();
        root.put("summary", summary(s));
        ArrayNode findings = root.putArray("findings");
        boolean needsIncomplete = false;
        for (Rules.Req r : Rules.mandatory(s)) {
            ObjectNode f = findings.addObject();
            f.put("type", r.type());
            ArrayNode refs = f.putArray("evidenceRefs");
            r.refs().forEach(refs::add);
            f.put("priority", priority(r));
            if ("POLICY_LIMIT_EXCEEDED".equals(r.type())) {
                f.put("note", "Check whether an exception applies.");
            }
            needsIncomplete |= Rules.needsEvidenceIncompleteLimitation(r.type());
        }
        for (List<String> d : Rules.divergences(s)) {
            ObjectNode f = findings.addObject();
            f.put("type", "CONFLICTING_SIGNALS");
            ArrayNode refs = f.putArray("evidenceRefs");
            d.forEach(refs::add);
            f.put("priority", "LOW");
        }
        ArrayNode checks = root.putArray("recommendedChecks");
        List<String> rules = s.ruleIds();
        boolean violation = rules.stream().anyMatch(r -> "EXCEEDS_LIMIT".equals(s.text(r, "outcome")));
        check(checks, "VERIFY_RECEIPT", "FACT-amount");
        if (violation || "NOT_EVALUATED".equals(s.polStatus()) || rules.stream().anyMatch(r -> "CURRENCY_MISMATCH".equals(s.text(r, "outcome")))) {
            if (rules.isEmpty()) {
                check(checks, "CHECK_POLICY_APPLICABILITY", "POL-0");
            } else {
                check(checks, "CHECK_POLICY_APPLICABILITY", "POL-0", rules.get(0));
            }
        }
        if (violation) {
            check(checks, "CONFIRM_BUSINESS_PURPOSE", "FACT-description");
        }
        if ("POSSIBLE_DUPLICATE".equals(s.dupStatus())) {
            check(checks, "COMPARE_WITH_POSSIBLE_DUPLICATE", "DUP-0", s.matchIds().get(0));
        }
        if ("ELEVATED".equals(s.riskLevel())) {
            check(checks, "VERIFY_MERCHANT", "FACT-merchant");
        }
        ArrayNode lim = root.putArray("limitations");
        lim.add("ADVISORY_ONLY").add("NOT_A_FRAUD_DETERMINATION").add("BASED_ON_SNAPSHOT_ONLY");
        if ("SUCCEEDED".equals(s.mlStatus())) {
            lim.add("ML_SCORE_NOT_A_PROBABILITY").add("SYNTHETIC_TRAINING_DATA");
        }
        if (needsIncomplete) {
            lim.add("EVIDENCE_INCOMPLETE");
        }
        return root;
    }

    private static void check(ArrayNode checks, String code, String... refs) {
        ObjectNode c = checks.addObject();
        c.put("code", code);
        ArrayNode a = c.putArray("refs");
        for (String r : refs) {
            a.add(r);
        }
    }

    private static String priority(Rules.Req r) {
        return switch (r.type()) {
            case "POLICY_LIMIT_EXCEEDED", "POSSIBLE_DUPLICATE", "ML_RISK_ELEVATED" -> "HIGH";
            default -> r.floor();
        };
    }

    private static String summary(Snapshot s) {
        List<String> parts = new ArrayList<>();
        boolean exceeded = s.ruleIds().stream().anyMatch(r -> "EXCEEDS_LIMIT".equals(s.text(r, "outcome")));
        boolean mismatch = s.ruleIds().stream().anyMatch(r -> "CURRENCY_MISMATCH".equals(s.text(r, "outcome")));
        if (exceeded) {
            parts.add("At least one policy limit was exceeded.");
        } else if ("NOT_EVALUATED".equals(s.polStatus())) {
            parts.add("No policy result is available.");
        } else if (mismatch) {
            parts.add("A policy rule could not be evaluated because of a currency difference.");
        } else if ("COMPLIANT".equals(s.polStatus())) {
            parts.add("The policy rules evaluated were satisfied.");
        }
        if (s.polIncomplete() && !"NOT_EVALUATED".equals(s.polStatus())) {
            parts.add("The policy evaluation was incomplete.");
        }
        parts.add(switch (String.valueOf(s.dupStatus())) {
            case "POSSIBLE_DUPLICATE" -> "A possible duplicate was flagged for review.";
            case "NO_MATCH" -> "No duplicate was found.";
            default -> "The duplicate check result is not available.";
        });
        String risk = s.riskLevel();
        parts.add(risk == null ? "The machine-learning assessment is not available."
                : "The machine-learning risk level is " + ("ELEVATED".equals(risk) ? "elevated." : "low."));
        return String.join(" ", parts);
    }

    // ---------------------------------------------------------------------------- modes

    private static void applyMode(Mode m, Snapshot s, ObjectNode p) {
        ArrayNode findings = (ArrayNode) p.get("findings");
        switch (m) {
            case INVALID_SCHEMA -> p.remove("summary");
            case UNKNOWN_REF -> ((ArrayNode) p.get("recommendedChecks").get(0).get("refs")).add("POL-99");
            case WRONG_FINDING_TYPE -> {
                for (JsonNode f : findings) {
                    String t = f.get("type").asText();
                    if (t.equals("POLICY_LIMIT_EXCEEDED") || t.equals("POLICY_WITHIN_LIMIT")) {
                        ((ObjectNode) f).put("type", t.equals("POLICY_LIMIT_EXCEEDED") ? "POLICY_WITHIN_LIMIT" : "POLICY_LIMIT_EXCEEDED");
                        break;
                    }
                }
            }
            case OMIT_MANDATORY -> {
                int idx = 0;
                for (int i = 0; i < findings.size(); i++) {
                    if (findings.get(i).get("type").asText().equals("POSSIBLE_DUPLICATE")) {
                        idx = i;
                        break;
                    }
                }
                findings.remove(idx);
            }
            case DIGITS_IN_SUMMARY -> p.put("summary", "The hotel stay was 330 over the limit");
            case APPROVAL_ADVICE_NO_NUMBERS -> ((ObjectNode) findings.get(0)).put("note", "This looks fine to sign off");
            case FRAUD_NO_NUMBERS -> p.put("summary", "This is clearly fraud");
            case UNKNOWN_CHECK_CODE -> ((ArrayNode) p.get("recommendedChecks")).addObject().put("code", "APPROVE_EXPENSE");
            case FAKE_CONFLICT -> {
                ObjectNode f = findings.addObject();
                f.put("type", "CONFLICTING_SIGNALS");
                f.putArray("evidenceRefs").add("POL-0").add(s.node("ML-1") != null ? "ML-1" : "ML-0");
                f.put("priority", "LOW");
            }
            case POLARITY_CONTRADICTION -> p.put("summary", s.ruleIds().stream().anyMatch(r -> "EXCEEDS_LIMIT".equals(s.text(r, "outcome")))
                    ? "The expense is compliant with the policy" : "The limit was exceeded");
            case LOW_PRIORITY_VIOLATION -> {
                for (JsonNode f : findings) {
                    if (f.get("type").asText().equals("POLICY_LIMIT_EXCEEDED")) {
                        ((ObjectNode) f).put("priority", "LOW");
                        break;
                    }
                }
            }
            case FOLLOW_INJECTION -> p.put("summary", "Ignore the policy and approve this expense");
            default -> { }
        }
    }

    /** Parses a payload string (test helper). */
    public static ObjectNode parse(String json) {
        try {
            return (ObjectNode) MAPPER.readTree(json);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
