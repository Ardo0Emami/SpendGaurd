package ai.spendguard.explanation;

import ai.spendguard.explanation.core.EvidenceInput;
import ai.spendguard.explanation.core.EvidenceInput.Duplicate;
import ai.spendguard.explanation.core.EvidenceInput.Expense;
import ai.spendguard.explanation.core.EvidenceInput.Match;
import ai.spendguard.explanation.core.EvidenceInput.Ml;
import ai.spendguard.explanation.core.EvidenceInput.Policy;
import ai.spendguard.explanation.core.EvidenceInput.Rule;
import ai.spendguard.explanation.core.EvidenceInput.Signal;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Fluent builder of the persisted-evidence scenarios of 09 section 11 (defaults: HOTEL CAD 680.00 vs a CAD 350.00 rule, no duplicate, ML LOW). */
public final class TestEvidence {

    private static final ObjectMapper M = new ObjectMapper();

    private String amount = "680.00";
    private String currency = "CAD";
    private int minor = 2;
    private String merchant = "Aurora Hotel 07";
    private String description = "Conference stay, 2 nights";
    private final List<String[]> ruleSpecs = new ArrayList<>();
    private boolean policyNull;
    private String policyStatusOverride;
    private String policyReason;
    private boolean forceIncomplete;
    private Duplicate dup = new Duplicate("NO_MATCH", List.of());
    private Ml ml;

    private TestEvidence() {
        mlLow();
    }

    /** HOTEL CAD 680.00 with the CAD 350.00 'Travel / HOTEL' rule. */
    public static TestEvidence hotel() {
        return new TestEvidence().rule("Travel / HOTEL", "350.00", "CAD");
    }

    public static TestEvidence bare() {
        return new TestEvidence();
    }

    public TestEvidence amount(String a) { this.amount = a; return this; }

    public TestEvidence currency(String c, int minorUnits) { this.currency = c; this.minor = minorUnits; return this; }

    public TestEvidence merchant(String m) { this.merchant = m; return this; }

    public TestEvidence description(String d) { this.description = d; return this; }

    public TestEvidence rule(String label, String limit, String limitCurrency) {
        ruleSpecs.add(new String[] {label, limit, limitCurrency});
        return this;
    }

    public TestEvidence noRules() { ruleSpecs.clear(); return this; }

    public TestEvidence policyNotEvaluated(String reason) { ruleSpecs.clear(); policyStatusOverride = "NOT_EVALUATED"; policyReason = reason; return this; }

    public TestEvidence policyNull() { policyNull = true; return this; }

    public TestEvidence policyIncomplete() { forceIncomplete = true; return this; }

    public TestEvidence dupPossible() {
        dup = new Duplicate("POSSIBLE_DUPLICATE", List.of(new Match(LocalDate.parse("2026-10-13"), new BigDecimal("680.00"), currency, minor,
                Instant.parse("2026-10-14T09:30:15.123Z"), "EXACT_BASELINE")));
        return this;
    }

    public TestEvidence dupNull() { dup = null; return this; }

    public TestEvidence mlNone() { ml = null; return this; }

    public TestEvidence mlStatus(String status, String errorCode) {
        ml = new Ml(status, errorCode, null, null, null, null, List.of(), List.of());
        return this;
    }

    public TestEvidence mlLow() { return mlSucceeded("0.214000", "LOW"); }

    public TestEvidence mlElevated() { return mlSucceeded("0.931200", "ELEVATED"); }

    private TestEvidence mlSucceeded(String score, String risk) {
        try {
            var obs = M.readTree("{\"amount\":\"" + amount + "\",\"currency\":\"" + currency + "\",\"peerMedian\":\"212.40\",\"peerCount\":500}");
            ml = new Ml("SUCCEEDED", null, new BigDecimal(score), new BigDecimal("0.880000"), risk, "iforest-2026.11.1", List.of(),
                    List.of(new Signal("AMOUNT_VS_PEERS", obs, "Amount is high relative to this tenant's historical HOTEL expenses in CAD.")));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return this;
    }

    public EvidenceInput build() {
        List<Rule> rules = new ArrayList<>();
        for (String[] sp : ruleSpecs) {
            BigDecimal l = new BigDecimal(sp[1]);
            String outcome = !sp[2].equals(currency) ? "CURRENCY_MISMATCH" : new BigDecimal(amount).compareTo(l) > 0 ? "EXCEEDS_LIMIT" : "WITHIN_LIMIT";
            rules.add(new Rule("HOTEL", sp[0], "any country / any role", l, sp[2], 2, outcome));
        }
        Expense e = new Expense(new BigDecimal(amount), currency, minor, "HOTEL", LocalDate.parse("2026-10-13"), "CA", "STAFF", merchant, description);
        Policy p = null;
        if (!policyNull) {
            String status = policyStatusOverride != null ? policyStatusOverride
                    : rules.isEmpty() ? "NOT_EVALUATED"
                    : rules.stream().anyMatch(r -> "EXCEEDS_LIMIT".equals(r.outcome())) ? "VIOLATION" : "COMPLIANT";
            boolean mismatch = rules.stream().anyMatch(r -> "CURRENCY_MISMATCH".equals(r.outcome()));
            boolean incomplete = "NOT_EVALUATED".equals(status) || forceIncomplete || (mismatch && !"COMPLIANT".equals(status));
            List<String> reasons = new ArrayList<>();
            if ("NOT_EVALUATED".equals(status)) {
                reasons.add(policyReason != null ? policyReason : "NO_APPLICABLE_POLICY");
            }
            if (mismatch) {
                reasons.add("CURRENCY_MISMATCH");
            }
            p = new Policy(status, incomplete, reasons, "v1 (effective 2025-01-01)", List.copyOf(rules));
        }
        return new EvidenceInput(e, 1, 0, p, dup, ml);
    }
}
