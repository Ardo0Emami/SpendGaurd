package ai.spendguard.explanation.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic fact sentences (09 section 4.4.2) and the deterministic evidence summary (3.5.1). Every value is copied from the snapshot
 * strings; nothing is computed here, so summary and AI explanation cannot disagree on a fact.
 */
public final class FactRenderer {

    public record SummaryItem(String evidenceRef, String fact) {}

    private final JsonNode facts;
    private final JsonNode reasonPhrases;
    private final JsonNode matchPhrases;

    public FactRenderer() {
        JsonNode t = Resources.get().templates();
        this.facts = t.get("facts");
        this.reasonPhrases = t.get("reasonPhrases");
        this.matchPhrases = t.get("matchTypePhrases");
    }

    public String render(Snapshot s, String type, List<String> refs) {
        Map<String, String> v = new HashMap<>();
        String expCcy = s.text("FACT-currency", "value");
        String template = facts.get(type).asText();
        switch (type) {
            case "POLICY_LIMIT_EXCEEDED", "POLICY_WITHIN_LIMIT" -> {
                String r = refs.stream().filter(Snapshot::isPolRule).findFirst().orElseThrow();
                v.put("category", s.text(r, "category"));
                v.put("amount", expCcy + " " + s.text("FACT-amount", "value"));
                v.put("limit", s.text(r, "limitCurrency") + " " + s.text(r, "limit"));
                v.put("rule", Text.unescape(s.text(r, "ruleLabel")));
                v.put("excess", s.text(r, "excessCurrency") + " " + s.text(r, "excess"));
            }
            case "POLICY_CURRENCY_MISMATCH" -> {
                String r = refs.stream().filter(Snapshot::isPolRule).findFirst().orElseThrow();
                v.put("rule", Text.unescape(s.text(r, "ruleLabel")));
                v.put("limitCurrency", s.text(r, "limitCurrency"));
                v.put("currency", expCcy);
            }
            case "POLICY_NOT_EVALUATED" -> v.put("reasonPhrase", reasons(s.node("POL-0")));
            case "MISSING_EVIDENCE" -> {
                boolean dup = refs.contains("DUP-0");
                v.put("domain", dup ? "duplicate check" : "policy");
                v.put("reasonPhrase", dup ? phrase(s.text("DUP-0", "reason")) : reasons(s.node("POL-0")));
            }
            case "POSSIBLE_DUPLICATE" -> {
                String m = refs.stream().filter(Snapshot::isDupMatch).findFirst().orElseThrow();
                v.put("matchTypePhrase", matchPhrases.path(s.text(m, "matchType")).asText(s.text(m, "matchType")));
                v.put("amount", s.text(m, "currency") + " " + s.text(m, "amount"));
                v.put("transactionDate", s.text(m, "transactionDate"));
                v.put("submittedAt", s.text(m, "submittedAt"));
            }
            case "ML_RISK_ELEVATED", "ML_RISK_LOW" -> {
                v.put("modelVersion", s.text("ML-1", "modelVersion"));
                v.put("score", s.text("ML-1", "score"));
                v.put("threshold", s.text("ML-1", "threshold"));
            }
            case "ML_NOT_AVAILABLE" -> {
                v.put("status", s.mlStatus());
                String ec = s.text("ML-0", "errorCode");
                v.put("errorCode", ec == null ? "NONE" : ec);
            }
            case "ML_SIGNAL" -> {
                String m = refs.stream().filter(Snapshot::isMlSignal).findFirst().orElseThrow();
                JsonNode n = s.node(m);
                JsonNode obs = n.get("observations");
                String ccy = obs.path("currency").asText(expCcy);
                String specific = type + "." + n.path("group").asText();
                if (facts.has(specific)) {
                    template = facts.get(specific).asText();
                    obs.fields().forEachRemaining(e -> v.put(e.getKey(), e.getValue().asText()));
                    v.put("amount", ccy + " " + obs.path("amount").asText());
                    v.put("peerMedian", ccy + " " + obs.path("peerMedian").asText());
                } else {
                    List<String> parts = new ArrayList<>();
                    for (Iterator<Map.Entry<String, JsonNode>> it = obs.fields(); it.hasNext(); ) {
                        var e = it.next();
                        parts.add(e.getKey() + " " + e.getValue().asText());
                    }
                    parts.sort(String::compareTo);
                    v.put("observed", String.join(", ", parts));
                }
                v.put("inference", Text.unescape(n.path("inference").asText()));
            }
            case "CONFLICTING_SIGNALS" -> {
                if (refs.stream().anyMatch(r -> r.startsWith("DUP-"))) {
                    template = facts.get("CONFLICTING_SIGNALS.DUP").asText();
                }
                v.put("policyStatus", s.polStatus());
                v.put("riskLevel", s.text("ML-1", "riskLevel"));
            }
            case "NO_DUPLICATE_FOUND" -> { }
            default -> throw new IllegalArgumentException("unknown finding type " + type);
        }
        String out = template;
        for (var e : v.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", e.getValue() == null ? "" : e.getValue());
        }
        return out;
    }

    private String reasons(JsonNode pol0) {
        List<String> out = new ArrayList<>();
        if (pol0 != null && pol0.has("reasons")) {
            pol0.get("reasons").forEach(r -> out.add(phrase(r.asText())));
        }
        if (out.isEmpty()) {
            out.add(phrase("INCOMPLETE_POLICY_EVALUATION"));
        }
        return String.join("; ", out);
    }

    private String phrase(String code) {
        if (code == null) {
            return "the reason was not recorded";
        }
        return reasonPhrases.has(code) ? reasonPhrases.get(code).asText() : code.toLowerCase().replace('_', ' ');
    }

    public static String limitationText(String code) {
        return Resources.get().templates().get("limitations").get(code).asText();
    }

    public static String checkText(String code) {
        return Resources.get().templates().get("checks").get(code).asText();
    }

    /** Deterministic evidence summary: one fact per mandatory item (4.4.1) plus the injection notice. Always available. */
    public List<SummaryItem> summary(Snapshot s) {
        Map<String, SummaryItem> items = new LinkedHashMap<>();
        for (Rules.Req r : Rules.mandatory(s)) {
            String ref = r.refs().get(r.refs().size() - 1);
            items.put(r.key(), new SummaryItem(ref, render(s, r.type(), r.refs())));
        }
        List<SummaryItem> out = new ArrayList<>(items.values());
        if (s.node("FACT-descriptionFlag").path("value").asBoolean(false)) {
            out.add(new SummaryItem("FACT-descriptionFlag", Resources.get().templates().get("notices").get("INSTRUCTION_LIKE_TEXT").asText()));
        }
        return out;
    }
}
