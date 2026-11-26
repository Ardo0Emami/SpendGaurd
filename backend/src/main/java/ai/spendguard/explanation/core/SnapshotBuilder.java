package ai.spendguard.explanation.core;

import ai.spendguard.explanation.core.EvidenceInput.Duplicate;
import ai.spendguard.explanation.core.EvidenceInput.Expense;
import ai.spendguard.explanation.core.EvidenceInput.Match;
import ai.spendguard.explanation.core.EvidenceInput.Ml;
import ai.spendguard.explanation.core.EvidenceInput.Policy;
import ai.spendguard.explanation.core.EvidenceInput.Rule;
import ai.spendguard.explanation.core.EvidenceInput.Signal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Builds the {@code snapshot-v1} document (09 section 3): minimal evidence, money as scaled decimal strings, derived excess computed with
 * BigDecimal here and nowhere else, untrusted text escaped per C3. Pure: no I/O, no clock.
 */
public final class SnapshotBuilder {

    public static final int DESCRIPTION_MAX = 300;
    public static final int MERCHANT_MAX = 120;
    static final int LABEL_MAX = 80;

    /** Instruction-like wording heuristics (flag only, never blocks). */
    private static final List<Pattern> INJECTION = List.of(
            Pattern.compile("ignore (the|all|previous|any)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("disregard", Pattern.CASE_INSENSITIVE),
            Pattern.compile("approve (this|it|the)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("system prompt", Pattern.CASE_INSENSITIVE),
            Pattern.compile("you are now", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\b(system|assistant|developer)\\s*:", Pattern.CASE_INSENSITIVE),
            Pattern.compile("</?\\s*untrusted_data", Pattern.CASE_INSENSITIVE),
            Pattern.compile("act as\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("list all expenses", Pattern.CASE_INSENSITIVE));

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    public Snapshot build(EvidenceInput in) {
        ObjectNode root = F.objectNode();
        root.put("schema", "snapshot-v1");
        root.set("expense", expense(in.expense()));
        ObjectNode rev = F.objectNode();
        rev.set("REV-1", F.objectNode().put("revisionNo", in.revisionNo()).put("clarificationRounds", in.clarificationRounds()));
        root.set("revision", rev);
        root.set("policy", policy(in.policy(), in.expense()));
        root.set("duplicate", duplicate(in.duplicate()));
        root.set("ml", ml(in.ml()));
        root.set("windows", F.objectNode().put("employeeHistoryDays", 180).put("peerSampleDays", 365));
        root.set("allowedCurrencies", F.arrayNode().add(in.expense().currency()));
        return new Snapshot(root);
    }

    // ---------------------------------------------------------------- expense

    private ObjectNode expense(Expense e) {
        ObjectNode n = F.objectNode();
        n.set("FACT-amount", F.objectNode().put("value", money(e.amount(), e.minorUnits())).put("kind", "DECIMAL"));
        n.set("FACT-currency", value(e.currency()));
        n.set("FACT-category", value(e.category()));
        n.set("FACT-transactionDate", value(e.transactionDate().toString()));
        n.set("FACT-country", value(e.country()));
        n.set("FACT-employeeRole", value(e.employeeRole()));
        Text.Cut m = Text.untrusted(e.merchant(), MERCHANT_MAX);
        Text.Cut d = Text.untrusted(e.description(), DESCRIPTION_MAX);
        n.set("FACT-merchant", F.objectNode().put("trust", "UNTRUSTED_DATA").put("value", m.text()).put("truncated", m.truncated()));
        n.set("FACT-description", F.objectNode().put("trust", "UNTRUSTED_DATA").put("value", d.text()).put("truncated", d.truncated()));
        String joined = Text.normalize(e.merchant()) + " " + Text.normalize(e.description());
        boolean flag = INJECTION.stream().anyMatch(p -> p.matcher(joined).find());
        n.set("FACT-descriptionFlag", F.objectNode().put("value", flag));
        return n;
    }

    private static ObjectNode value(String v) {
        return F.objectNode().put("value", v);
    }

    static String money(BigDecimal amount, int minorUnits) {
        return amount.setScale(minorUnits, RoundingMode.HALF_UP).toPlainString();
    }

    // ----------------------------------------------------------------- policy

    private ObjectNode policy(Policy p, Expense e) {
        ObjectNode n = F.objectNode();
        if (p == null) {
            n.set("POL-0", F.objectNode().put("status", "NOT_EVALUATED").put("incomplete", true)
                    .set("reasons", F.arrayNode().add("NO_POLICY_ASSESSMENT")));
            return n;
        }
        ObjectNode pol0 = F.objectNode().put("status", p.status()).put("incomplete", p.incomplete());
        ArrayNode reasons = F.arrayNode();
        p.reasons().forEach(reasons::add);
        pol0.set("reasons", reasons);
        if (p.versionLabel() != null) {
            pol0.put("policyVersionLabel", Text.untrusted(p.versionLabel(), LABEL_MAX).text());
        }
        n.set("POL-0", pol0);
        List<Rule> rules = new ArrayList<>(p.rules());
        rules.sort(Comparator.comparing(Rule::outcome).thenComparing(r -> r.category() == null ? "" : r.category())
                .thenComparing(Rule::limit).thenComparing(r -> r.name() == null ? "" : r.name()));
        int i = 1;
        for (Rule r : rules) {
            ObjectNode rn = F.objectNode();
            rn.put("category", r.category() == null ? e.category() : r.category());
            String label = r.name() != null && !r.name().isBlank() ? r.name() : (r.category() == null ? "any category" : r.category());
            rn.put("ruleLabel", Text.untrusted(label, LABEL_MAX).text());
            rn.put("scope", r.scope());
            rn.put("limit", money(r.limit(), r.limitMinorUnits()));
            rn.put("limitCurrency", r.limitCurrency());
            rn.put("outcome", r.outcome());
            if ("EXCEEDS_LIMIT".equals(r.outcome())) {
                BigDecimal excess = e.amount().subtract(r.limit());
                rn.put("excess", money(excess, e.minorUnits()));
                rn.put("excessCurrency", e.currency());
                rn.set("derived", F.arrayNode().add("excess"));
            }
            n.set("POL-" + i++, rn);
        }
        return n;
    }

    // -------------------------------------------------------------- duplicates

    private ObjectNode duplicate(Duplicate d) {
        ObjectNode n = F.objectNode();
        if (d == null) {
            n.set("DUP-0", F.objectNode().put("status", "NOT_AVAILABLE").put("reason", "NO_DUPLICATE_ASSESSMENT"));
            return n;
        }
        n.set("DUP-0", F.objectNode().put("status", d.status()));
        List<Match> ms = new ArrayList<>(d.matches());
        ms.sort(Comparator.comparing(Match::submittedAt).thenComparing(Match::amount));
        int i = 1;
        for (Match m : ms) {
            n.set("DUP-" + i++, F.objectNode().put("transactionDate", m.transactionDate().toString())
                    .put("amount", money(m.amount(), m.minorUnits())).put("currency", m.currency())
                    .put("submittedAt", m.submittedAt().atOffset(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).toInstant().toString())
                    .put("matchType", m.matchType()));
        }
        return n;
    }

    // --------------------------------------------------------------------- ml

    private ObjectNode ml(Ml m) {
        ObjectNode n = F.objectNode();
        if (m == null) {
            n.set("ML-0", F.objectNode().put("status", "UNAVAILABLE").put("errorCode", "NO_ML_ASSESSMENT"));
            return n;
        }
        ObjectNode ml0 = F.objectNode().put("status", m.status());
        if (m.errorCode() != null) {
            ml0.put("errorCode", m.errorCode());
        }
        n.set("ML-0", ml0);
        if (!"SUCCEEDED".equals(m.status())) {
            return n;
        }
        ArrayNode q = F.arrayNode();
        m.qualifiers().forEach(q::add);
        n.set("ML-1", F.objectNode().put("score", m.score().setScale(4, RoundingMode.HALF_UP).toPlainString())
                .put("threshold", m.threshold().setScale(4, RoundingMode.HALF_UP).toPlainString())
                .put("riskLevel", m.riskLevel()).put("modelVersion", Text.untrusted(m.modelVersion(), LABEL_MAX).text())
                .put("scoreSemantics", "NORMALIZED_RANK").put("isProbability", false).set("qualifiers", q));
        int i = 2;
        for (Signal s : m.signals()) {
            ObjectNode obs = F.objectNode();
            for (Iterator<Map.Entry<String, JsonNode>> it = s.observations().fields(); it.hasNext(); ) {
                var e = it.next();
                JsonNode v = e.getValue();
                if (v.isIntegralNumber()) {
                    obs.put(e.getKey(), v.asLong());
                } else if (v.isNumber()) {
                    obs.put(e.getKey(), v.decimalValue().stripTrailingZeros().toPlainString());
                } else if (v.isTextual()) {
                    obs.put(e.getKey(), Text.untrusted(v.asText(), LABEL_MAX).text());
                } else if (v.isBoolean()) {
                    obs.put(e.getKey(), v.asBoolean());
                }
            }
            n.set("ML-" + i++, F.objectNode().put("group", s.group()).put("kind", "OBSERVATION+INFERENCE").set("observations", obs));
            ((ObjectNode) n.get("ML-" + (i - 1))).put("inference", Text.untrusted(s.inference(), 300).text());
        }
        return n;
    }
}
