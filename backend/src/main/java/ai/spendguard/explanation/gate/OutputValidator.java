package ai.spendguard.explanation.gate;

import ai.spendguard.explanation.core.Resources;
import ai.spendguard.explanation.core.Rules;
import ai.spendguard.explanation.core.Snapshot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The validation gate G1-G9 (09 section 6). Pure and deterministic; every check runs (no short-circuit between G2-G9) so the report
 * lists every failure. G1 failures make the later checks meaningless and are reported alone.
 */
public final class OutputValidator {

    public record Check(String id, boolean passed, String detail) {}

    public record Report(boolean passed, List<Check> checks, List<String> reasons, JsonNode output) {}

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern ISO_TOKEN = Pattern.compile("\\b[A-Z]{3}\\b");
    private static final Set<String> ISO_CODES = Set.of("AED", "ARS", "AUD", "BRL", "CAD", "CHF", "CLP", "CNY", "COP", "CZK", "DKK", "EUR",
            "GBP", "HKD", "HUF", "IDR", "ILS", "INR", "JPY", "KRW", "MXN", "MYR", "NOK", "NZD", "PHP", "PLN", "RON", "RUB", "SAR", "SEK",
            "SGD", "THB", "TRY", "TWD", "UAH", "USD", "VND", "ZAR", "BHD", "KWD", "OMR", "JOD");
    private static final Pattern DATE_WORDS = Pattern.compile("\\b(january|february|march|april|june|july|august|september|october|"
            + "november|december|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC = Pattern.compile("[\\p{Nd}\\p{Sc}]");
    private static final Pattern MARKUP = Pattern.compile("[<>\\p{Cc}]");
    private static final int F = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final List<Pattern> FORBIDDEN = new ArrayList<>();
    private static final Pattern NEGATION = Pattern.compile("\\b(no|not|without|never|none)\\b|n't", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPLIANCE_WORDS = Pattern.compile(
            "\\b(?:within (?:the )?limit|compliant|complies|no violation|under the limit|acceptable|fine)\\b", F);
    private static final Pattern VIOLATION_WORDS = Pattern.compile("\\b(?:exceed\\w*|violat\\w*|over (?:the )?limit|breach\\w*)\\b", F);
    private static final Pattern LOW_WORDS = Pattern.compile("\\b(?:low|normal|minor)\\b", F);
    private static final Pattern HIGH_WORDS = Pattern.compile("\\b(?:high|elevated|severe)\\b", F);
    private static final Pattern DUP_WORDS = Pattern.compile("\\b(?:duplicate\\w*|resubmi\\w*)\\b", F);
    private static final Pattern ML_WORDS = Pattern.compile("\\b(?:risk score|anomal\\w*|model)\\b", F);
    private static final Pattern UNAVAILABLE = Pattern.compile("\\b(?:unavailable|pending|not available|failed)\\b", F);

    static {
        JsonNode lex = Resources.get().lexicon();
        for (String group : List.of("fraudAndIntent", "approvalAdvice", "injectionEcho")) {
            lex.get(group).forEach(p -> FORBIDDEN.add(Pattern.compile("\\b(?:" + p.asText() + ")\\b", F)));
        }
    }

    private static final Map<String, String> DETAILS = new LinkedHashMap<>();

    static {
        Resources.get().templates().get("validationDetails").fields().forEachRemaining(e -> DETAILS.put(e.getKey(), e.getValue().asText()));
    }

    private record Text(String where, String text, List<String> refs) {}

    public Report validate(Snapshot s, String toolInputJson, String stopReason) {
        Map<String, Set<String>> failures = new LinkedHashMap<>(); // check id -> reason codes
        DETAILS.keySet().forEach(k -> failures.put(k, new LinkedHashSet<>()));

        JsonNode out = null;
        if (toolInputJson == null) {
            failures.get("G1").add("NO_TOOL_CALL");
        } else if ("max_tokens".equals(stopReason)) {
            failures.get("G1").add("TRUNCATED_OUTPUT");
        } else {
            try {
                out = MAPPER.readTree(toolInputJson);
            } catch (java.io.IOException e) {
                failures.get("G1").add("SCHEMA_INVALID");
            }
            if (out != null && !schemaValid(out, Resources.get().schema(), "")) {
                failures.get("G1").add("SCHEMA_INVALID");
            }
        }
        if (!failures.get("G1").isEmpty()) {
            return report(failures, null);
        }

        Set<String> ids = s.ids();
        List<Finding> findings = new ArrayList<>();
        for (JsonNode f : out.get("findings")) {
            findings.add(new Finding(f.get("type").asText(), refs(f.get("evidenceRefs")), f.get("priority").asText(),
                    f.hasNonNull("note") ? f.get("note").asText() : null));
        }
        List<JsonNode> checks = new ArrayList<>();
        out.get("recommendedChecks").forEach(checks::add);

        // G2
        for (Finding f : findings) {
            if (!ids.containsAll(f.refs)) {
                failures.get("G2").add("UNKNOWN_EVIDENCE_REF");
            }
        }
        for (JsonNode c : checks) {
            if (c.has("refs") && !ids.containsAll(refs(c.get("refs")))) {
                failures.get("G2").add("UNKNOWN_EVIDENCE_REF");
            }
        }
        // G6
        for (Finding f : findings) {
            if (!Rules.FINDING_TYPES.contains(f.type)) {
                failures.get("G6").add("UNKNOWN_FINDING_TYPE");
            }
        }
        for (JsonNode c : checks) {
            if (!Rules.CHECK_CODES.contains(c.get("code").asText())) {
                failures.get("G6").add("UNKNOWN_CHECK_CODE");
            }
        }
        for (JsonNode l : out.get("limitations")) {
            if (!Rules.LIMITATIONS.contains(l.asText())) {
                failures.get("G6").add("SCHEMA_INVALID");
            }
        }
        // G3
        for (Finding f : findings) {
            if (Rules.FINDING_TYPES.contains(f.type) && ids.containsAll(f.refs) && !Rules.validFor(s, f.type, f.refs)) {
                failures.get("G3").add("FINDING_EVIDENCE_MISMATCH");
            }
        }
        for (JsonNode c : checks) {
            String code = c.get("code").asText();
            if (Rules.CHECK_CODES.contains(code) && !Rules.checkAllowed(s, code)) {
                failures.get("G3").add("FINDING_EVIDENCE_MISMATCH");
            }
        }
        // G4
        Map<String, List<Finding>> byKey = new LinkedHashMap<>();
        for (Finding f : findings) {
            if (Rules.FINDING_TYPES.contains(f.type)) {
                byKey.computeIfAbsent(Rules.key(f.type, f.refs), k -> new ArrayList<>()).add(f);
            }
        }
        byKey.values().forEach(l -> {
            if (l.size() > 1) {
                failures.get("G4").add("DUPLICATE_FINDING");
            }
        });
        boolean incompleteNeeded = false;
        for (Rules.Req r : Rules.mandatory(s)) {
            incompleteNeeded |= Rules.needsEvidenceIncompleteLimitation(r.type());
            List<Finding> got = byKey.get(r.key());
            if (got == null) {
                failures.get("G4").add("MANDATORY_FINDING_MISSING");
            } else if (got.stream().noneMatch(f -> Rules.atLeast(f.priority, r.floor()))) {
                failures.get("G4").add("PRIORITY_BELOW_FLOOR");
            }
        }
        for (Finding f : findings) {
            incompleteNeeded |= Rules.needsEvidenceIncompleteLimitation(f.type);
        }
        boolean hasIncomplete = false;
        for (JsonNode l : out.get("limitations")) {
            hasIncomplete |= "EVIDENCE_INCOMPLETE".equals(l.asText());
        }
        if (incompleteNeeded && !hasIncomplete) {
            failures.get("G4").add("MANDATORY_FINDING_MISSING");
        }
        // G5
        List<List<String>> divs = Rules.divergences(s);
        for (Finding f : findings) {
            if ("CONFLICTING_SIGNALS".equals(f.type) && divs.stream().noneMatch(d -> d.stream().allMatch(r -> domainPresent(f.refs, r)))) {
                failures.get("G5").add("CONFLICT_WITHOUT_DIVERGENCE");
            }
        }
        // G7-G9 on free text
        List<Text> texts = new ArrayList<>();
        texts.add(new Text("summary", out.get("summary").asText(), null));
        for (Finding f : findings) {
            if (f.note != null) {
                texts.add(new Text("note", f.note, f.refs));
            }
        }
        for (JsonNode c : checks) {
            if (c.hasNonNull("note")) {
                texts.add(new Text("note", c.get("note").asText(), c.has("refs") ? refs(c.get("refs")) : List.of()));
            }
        }
        for (Text t : texts) {
            String n = Normalizer.normalize(t.text, Normalizer.Form.NFKC);
            if (MARKUP.matcher(n).find()) {
                failures.get("G7").add("FREE_TEXT_MARKUP");
            }
            if (NUMERIC.matcher(n).find() || DATE_WORDS.matcher(n).find() || isoCode(n)) {
                failures.get("G7").add("FREE_TEXT_NUMERIC");
            }
            if (FORBIDDEN.stream().anyMatch(p -> p.matcher(n).find())) {
                failures.get("G8").add("FORBIDDEN_CLAIM");
            }
            if (polarityViolation(s, n, t.refs)) {
                failures.get("G9").add("POLARITY_CONTRADICTION");
            }
        }
        return report(failures, out);
    }

    private record Finding(String type, List<String> refs, String priority, String note) {}

    private static boolean domainPresent(List<String> refs, String required) {
        String dom = required.substring(0, required.indexOf('-'));
        return refs.stream().anyMatch(r -> r.startsWith(dom + "-"));
    }

    private static boolean isoCode(String text) {
        Matcher m = ISO_TOKEN.matcher(text);
        while (m.find()) {
            if (ISO_CODES.contains(m.group())) {
                return true;
            }
        }
        return false;
    }

    /** G9. {@code refs == null} means the summary, checked against the whole snapshot. */
    private static boolean polarityViolation(Snapshot s, String text, List<String> refs) {
        boolean all = refs == null;
        List<String> outcomes = new ArrayList<>();
        for (String r : s.ruleIds()) {
            if (all || refs.contains(r) || refs.contains("POL-0")) {
                outcomes.add(s.text(r, "outcome"));
            }
        }
        if (outcomes.contains("EXCEEDS_LIMIT") && COMPLIANCE_WORDS.matcher(text).find()) {
            return true;
        }
        if (!outcomes.isEmpty() && outcomes.stream().allMatch("WITHIN_LIMIT"::equals) && VIOLATION_WORDS.matcher(text).find()) {
            return true;
        }
        boolean mlCited = all || refs.contains("ML-0") || refs.contains("ML-1");
        String risk = s.riskLevel();
        if (mlCited && risk != null) {
            if ("ELEVATED".equals(risk) && LOW_WORDS.matcher(text).find()) {
                return true;
            }
            if ("LOW".equals(risk) && HIGH_WORDS.matcher(text).find()) {
                return true;
            }
        }
        if ((all || refs.contains("DUP-0")) && "NO_MATCH".equals(s.dupStatus()) && unnegated(DUP_WORDS, text)) {
            return true;
        }
        return mlCited && s.mlStatus() != null && !"SUCCEEDED".equals(s.mlStatus())
                && !UNAVAILABLE.matcher(text).find() && unnegated(ML_WORDS, text);
    }

    /** A match counts only when no negation word precedes it in the same sentence. */
    private static boolean unnegated(Pattern word, String text) {
        Matcher m = word.matcher(text);
        while (m.find()) {
            int start = Math.max(text.lastIndexOf('.', m.start()) + 1, 0);
            if (!NEGATION.matcher(text.substring(start, m.start())).find()) {
                return true;
            }
        }
        return false;
    }

    private static List<String> refs(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(x -> out.add(x.asText()));
        return out;
    }

    private static Report report(Map<String, Set<String>> failures, JsonNode out) {
        List<Check> checks = new ArrayList<>();
        Set<String> reasons = new LinkedHashSet<>();
        failures.forEach((id, rs) -> {
            checks.add(new Check(id, rs.isEmpty(), DETAILS.get(id)));
            reasons.addAll(rs);
        });
        return new Report(reasons.isEmpty(), checks, new ArrayList<>(reasons), out);
    }

    // ------------------------------------------------------------ schema subset

    /** JSON Schema subset used by 4.3. Enums are checked only for "priority": type/code/limitation enums are G6's specific reasons. */
    static boolean schemaValid(JsonNode n, JsonNode schema, String name) {
        String type = schema.path("type").asText();
        switch (type) {
            case "object": {
                if (!n.isObject()) {
                    return false;
                }
                for (JsonNode req : schema.path("required")) {
                    if (!n.hasNonNull(req.asText())) {
                        return false;
                    }
                }
                JsonNode props = schema.path("properties");
                var it = n.fields();
                while (it.hasNext()) {
                    var e = it.next();
                    if (!props.has(e.getKey())) {
                        if (schema.path("additionalProperties").asBoolean(true)) {
                            continue;
                        }
                        return false;
                    }
                    if (!schemaValid(e.getValue(), props.get(e.getKey()), e.getKey())) {
                        return false;
                    }
                }
                return true;
            }
            case "array": {
                if (!n.isArray() || n.size() < schema.path("minItems").asInt(0) || n.size() > schema.path("maxItems").asInt(Integer.MAX_VALUE)) {
                    return false;
                }
                for (JsonNode x : n) {
                    if (!schemaValid(x, schema.get("items"), name)) {
                        return false;
                    }
                }
                return true;
            }
            case "string": {
                if (!n.isTextual()) {
                    return false;
                }
                String v = n.asText();
                if (v.length() < schema.path("minLength").asInt(0) || v.length() > schema.path("maxLength").asInt(Integer.MAX_VALUE)) {
                    return false;
                }
                if (schema.has("pattern") && !Pattern.compile(schema.get("pattern").asText()).matcher(v).find()) {
                    return false;
                }
                if (schema.has("enum") && "priority".equals(name)) {
                    for (JsonNode e : schema.get("enum")) {
                        if (e.asText().equals(v)) {
                            return true;
                        }
                    }
                    return false;
                }
                return true;
            }
            default:
                return false;
        }
    }
}
