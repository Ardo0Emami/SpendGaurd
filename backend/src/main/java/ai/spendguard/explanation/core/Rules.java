package ai.spendguard.explanation.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** The finding catalogue of 09 section 4.4.1 as code: mandatory items, validity per type, divergences, priority floors. */
public final class Rules {

    public static final List<String> FINDING_TYPES = List.of("POLICY_LIMIT_EXCEEDED", "POLICY_WITHIN_LIMIT", "POLICY_NOT_EVALUATED",
            "POLICY_CURRENCY_MISMATCH", "POSSIBLE_DUPLICATE", "NO_DUPLICATE_FOUND", "ML_RISK_ELEVATED", "ML_RISK_LOW", "ML_NOT_AVAILABLE",
            "ML_SIGNAL", "CONFLICTING_SIGNALS", "MISSING_EVIDENCE");
    public static final List<String> CHECK_CODES = List.of("VERIFY_RECEIPT", "CONFIRM_BUSINESS_PURPOSE", "COMPARE_WITH_POSSIBLE_DUPLICATE",
            "VERIFY_MERCHANT", "CHECK_POLICY_APPLICABILITY", "REQUEST_EMPLOYEE_CLARIFICATION");
    public static final List<String> LIMITATIONS = List.of("ADVISORY_ONLY", "NOT_A_FRAUD_DETERMINATION", "ML_SCORE_NOT_A_PROBABILITY",
            "SYNTHETIC_TRAINING_DATA", "EVIDENCE_INCOMPLETE", "BASED_ON_SNAPSHOT_ONLY");
    public static final List<String> PRIORITIES = List.of("HIGH", "MEDIUM", "LOW");

    private static final Map<String, Integer> RANK = Map.of("HIGH", 3, "MEDIUM", 2, "LOW", 1);
    private static final List<String> NEEDS_INCOMPLETE = List.of("MISSING_EVIDENCE", "POLICY_NOT_EVALUATED", "ML_NOT_AVAILABLE");

    private Rules() {}

    /** One mandatory finding: type, the refs it must cite, its identity key (exactly one finding per key) and its priority floor. */
    public record Req(String type, List<String> refs, String key, String floor) {}

    public static boolean atLeast(String priority, String floor) {
        return RANK.getOrDefault(priority, 0) >= RANK.get(floor);
    }

    /** Identity of a finding for the "exactly once" rule: type plus the evidence item it is about. */
    public static String key(String type, List<String> refs) {
        switch (type) {
            case "POLICY_LIMIT_EXCEEDED", "POLICY_WITHIN_LIMIT", "POLICY_CURRENCY_MISMATCH" -> {
                return type + "|" + refs.stream().filter(Snapshot::isPolRule).findFirst().orElse(String.join(",", new TreeSet<>(refs)));
            }
            case "POSSIBLE_DUPLICATE" -> {
                return type + "|" + refs.stream().filter(Snapshot::isDupMatch).findFirst().orElse(String.join(",", new TreeSet<>(refs)));
            }
            default -> {
                return type + "|" + String.join(",", new TreeSet<>(refs));
            }
        }
    }

    public static boolean needsEvidenceIncompleteLimitation(String type) {
        return NEEDS_INCOMPLETE.contains(type);
    }

    public static List<Req> mandatory(Snapshot s) {
        List<Req> out = new ArrayList<>();
        for (String r : s.ruleIds()) {
            String o = s.text(r, "outcome");
            if ("EXCEEDS_LIMIT".equals(o)) {
                out.add(req("POLICY_LIMIT_EXCEEDED", List.of(r), "MEDIUM"));
            } else if ("CURRENCY_MISMATCH".equals(o)) {
                out.add(req("POLICY_CURRENCY_MISMATCH", List.of(r), "MEDIUM"));
            } else if ("WITHIN_LIMIT".equals(o) && "COMPLIANT".equals(s.polStatus())) {
                out.add(req("POLICY_WITHIN_LIMIT", List.of(r), "LOW"));
            }
        }
        if ("NOT_EVALUATED".equals(s.polStatus())) {
            out.add(req("POLICY_NOT_EVALUATED", List.of("POL-0"), "MEDIUM"));
        } else if (s.polIncomplete()) {
            out.add(req("MISSING_EVIDENCE", List.of("POL-0"), "MEDIUM"));
        }
        String dup = s.dupStatus();
        if ("POSSIBLE_DUPLICATE".equals(dup)) {
            for (String m : s.matchIds()) {
                out.add(req("POSSIBLE_DUPLICATE", List.of("DUP-0", m), "MEDIUM"));
            }
        } else if ("NO_MATCH".equals(dup)) {
            out.add(req("NO_DUPLICATE_FOUND", List.of("DUP-0"), "LOW"));
        } else if ("NOT_AVAILABLE".equals(dup)) {
            out.add(req("MISSING_EVIDENCE", List.of("DUP-0"), "MEDIUM"));
        }
        if ("SUCCEEDED".equals(s.mlStatus())) {
            out.add("ELEVATED".equals(s.riskLevel()) ? req("ML_RISK_ELEVATED", List.of("ML-0", "ML-1"), "MEDIUM")
                    : req("ML_RISK_LOW", List.of("ML-0", "ML-1"), "LOW"));
        } else {
            out.add(req("ML_NOT_AVAILABLE", List.of("ML-0"), "MEDIUM"));
        }
        return out;
    }

    private static Req req(String type, List<String> refs, String floor) {
        return new Req(type, refs, key(type, refs), floor);
    }

    /** Real divergences (4.4.1 CONFLICTING_SIGNALS a-c) as the ref lists a finding must cite. */
    public static List<List<String>> divergences(Snapshot s) {
        List<List<String>> out = new ArrayList<>();
        String risk = s.riskLevel();
        if (risk == null) {
            return out;
        }
        if (("VIOLATION".equals(s.polStatus()) && "LOW".equals(risk)) || ("COMPLIANT".equals(s.polStatus()) && "ELEVATED".equals(risk))) {
            out.add(List.of("POL-0", "ML-1"));
        }
        if ("POSSIBLE_DUPLICATE".equals(s.dupStatus()) && "LOW".equals(risk)) {
            out.add(List.of("DUP-0", "ML-1"));
        }
        return out;
    }

    /** G3: does the "valid when" condition of {@code type} hold on the cited refs? Unknown refs are G2's business (treated as mismatch here). */
    public static boolean validFor(Snapshot s, String type, List<String> refs) {
        if (refs.isEmpty()) {
            return false;
        }
        switch (type) {
            case "POLICY_LIMIT_EXCEEDED":
                return ruleWith(s, refs, "EXCEEDS_LIMIT");
            case "POLICY_WITHIN_LIMIT":
                return ruleWith(s, refs, "WITHIN_LIMIT");
            case "POLICY_CURRENCY_MISMATCH":
                return ruleWith(s, refs, "CURRENCY_MISMATCH");
            case "POLICY_NOT_EVALUATED":
                return refs.equals(List.of("POL-0")) && "NOT_EVALUATED".equals(s.polStatus());
            case "POSSIBLE_DUPLICATE":
                return refs.size() == 2 && refs.contains("DUP-0") && "POSSIBLE_DUPLICATE".equals(s.dupStatus())
                        && refs.stream().anyMatch(r -> Snapshot.isDupMatch(r) && s.node(r) != null);
            case "NO_DUPLICATE_FOUND":
                return refs.equals(List.of("DUP-0")) && "NO_MATCH".equals(s.dupStatus());
            case "ML_RISK_ELEVATED":
                return sameSet(refs, List.of("ML-0", "ML-1")) && "ELEVATED".equals(s.riskLevel());
            case "ML_RISK_LOW":
                return sameSet(refs, List.of("ML-0", "ML-1")) && "LOW".equals(s.riskLevel());
            case "ML_NOT_AVAILABLE":
                return refs.equals(List.of("ML-0")) && s.mlStatus() != null && !"SUCCEEDED".equals(s.mlStatus());
            case "ML_SIGNAL":
                return refs.size() == 1 && Snapshot.isMlSignal(refs.get(0)) && "SUCCEEDED".equals(s.mlStatus()) && s.node(refs.get(0)) != null;
            case "CONFLICTING_SIGNALS":
                return refs.stream().map(r -> r.substring(0, r.indexOf('-'))).distinct()
                        .filter(d -> d.equals("POL") || d.equals("DUP") || d.equals("ML")).count() >= 2;
            case "MISSING_EVIDENCE":
                if (refs.equals(List.of("DUP-0"))) {
                    return "NOT_AVAILABLE".equals(s.dupStatus());
                }
                return refs.equals(List.of("POL-0")) && s.polIncomplete();
            default:
                return false;
        }
    }

    private static boolean ruleWith(Snapshot s, List<String> refs, String outcome) {
        return refs.size() == 1 && Snapshot.isPolRule(refs.get(0)) && s.node(refs.get(0)) != null && outcome.equals(s.text(refs.get(0), "outcome"));
    }

    private static boolean sameSet(List<String> a, List<String> b) {
        return new TreeSet<>(a).equals(new TreeSet<>(b));
    }

    /** Check codes that need evidence support (G3 for checks). */
    public static boolean checkAllowed(Snapshot s, String code) {
        return !"COMPARE_WITH_POSSIBLE_DUPLICATE".equals(code) || "POSSIBLE_DUPLICATE".equals(s.dupStatus());
    }
}
