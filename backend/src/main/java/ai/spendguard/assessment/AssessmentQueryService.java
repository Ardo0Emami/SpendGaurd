package ai.spendguard.assessment;

import ai.spendguard.assessment.MlAssessmentQuery.MlAssessmentView;
import ai.spendguard.shared.crypto.Sha256;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.money.CurrencyCatalog;
import ai.spendguard.shared.time.Wire;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Read side of the three assessments of a revision (wire shapes of Doc/10 sections 3.6 and 4.2) and the {@code evidenceToken}
 * of Doc/07 section 4.2. The ML part comes through the {@link MlAssessmentQuery} port.
 */
@Service
public class AssessmentQueryService {

    public record PolicyBrief(UUID id, String overall, boolean incomplete) {}

    public record DuplicateBrief(UUID id, String status) {}

    /** The active assessments of one revision and the token over them. */
    public record Evidence(PolicyBrief policy, DuplicateBrief duplicate, MlAssessmentView ml, String token) {}

    private final JdbcClient jdbc;
    private final MlAssessmentQuery ml;
    private final CurrencyCatalog currencies;
    private final ObjectMapper json;

    public AssessmentQueryService(JdbcClient jdbc, MlAssessmentQuery ml, CurrencyCatalog currencies, ObjectMapper json) {
        this.jdbc = jdbc;
        this.ml = ml;
        this.currencies = currencies;
        this.json = json;
    }

    /** {@code locked}: read the ML row with UPDLOCK (the caller holds the revision lock, lock order D1). */
    public Evidence evidence(UUID tenantId, UUID revisionId, boolean locked) {
        PolicyBrief policy = jdbc.sql("SELECT id, overall_result, incomplete FROM policy_assessment WHERE tenant_id = :t AND revision_id = :r")
                .param("t", tenantId).param("r", revisionId)
                .query((rs, i) -> new PolicyBrief(Rows.uuid(rs, "id"), rs.getString("overall_result"), rs.getBoolean("incomplete"))).optional().orElse(null);
        DuplicateBrief dup = jdbc.sql("SELECT id, status FROM duplicate_assessment WHERE tenant_id = :t AND revision_id = :r")
                .param("t", tenantId).param("r", revisionId)
                .query((rs, i) -> new DuplicateBrief(Rows.uuid(rs, "id"), rs.getString("status"))).optional().orElse(null);
        Optional<MlAssessmentView> m = locked ? ml.activeForRevisionLocked(tenantId, revisionId) : ml.activeForRevision(tenantId, revisionId);
        return new Evidence(policy, dup, m.orElse(null), token(policy, dup, m.orElse(null)));
    }

    /** SHA-256 over the canonical (assessment id, status, risk level) list of the active assessments. */
    public static String token(PolicyBrief p, DuplicateBrief d, MlAssessmentView m) {
        String canonical = "POLICY:" + (p == null ? "none" : p.id() + ":" + p.overall())
                + "|DUPLICATE:" + (d == null ? "none" : d.id() + ":" + d.status())
                + "|ML:" + (m == null ? "none" : m.id() + ":" + m.status() + ":" + m.riskLevel());
        return "sha256:" + Sha256.hex(canonical);
    }

    public Map<String, Object> bundle(UUID tenantId, UUID revisionId, boolean policyOnly) {
        Evidence e = evidence(tenantId, revisionId, false);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("policy", policyView(tenantId, revisionId));
        if (!policyOnly) {
            m.put("duplicate", duplicateView(tenantId, revisionId));
            m.put("ml", e.ml() == null ? null : mlView(e.ml()));
            m.put("evidenceToken", e.token());
        }
        return m;
    }

    public Map<String, Object> policyView(UUID tenantId, UUID revisionId) {
        return jdbc.sql("""
                        SELECT id, overall_result, incomplete, reasons_json, evaluated_at FROM policy_assessment
                        WHERE tenant_id = :t AND revision_id = :r""").param("t", tenantId).param("r", revisionId).query((rs, i) -> {
            UUID id = Rows.uuid(rs, "id");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("overall", rs.getString("overall_result"));
            m.put("incomplete", rs.getBoolean("incomplete"));
            m.put("reasons", readArray(rs.getString("reasons_json")));
            List<Map<String, Object>> versions = jdbc.sql("""
                            SELECT pv.id, pv.policy_id, pv.version_no, pv.effective_from FROM policy_assessment_policy_version x
                            JOIN policy_version pv ON pv.tenant_id = x.tenant_id AND pv.id = x.policy_version_id
                            WHERE x.tenant_id = :t AND x.assessment_id = :a ORDER BY pv.policy_id""").param("t", tenantId).param("a", id)
                    .query((r2, n) -> {
                        Map<String, Object> v = new LinkedHashMap<>();
                        v.put("id", Rows.uuid(r2, "id"));
                        v.put("policyId", Rows.uuid(r2, "policy_id"));
                        v.put("versionNo", r2.getInt("version_no"));
                        v.put("effectiveFrom", r2.getObject("effective_from", LocalDate.class).toString());
                        return v;
                    }).list();
            m.put("policyVersion", versions.isEmpty() ? null : versions.get(0));
            m.put("policyVersions", versions);
            m.put("ruleResults", jdbc.sql("""
                            SELECT rule_id, outcome, evaluated_amount, expense_currency, limit_amount, limit_currency, excess_amount, rule_snapshot_json
                            FROM policy_assessment_rule_result WHERE tenant_id = :t AND assessment_id = :a ORDER BY id""")
                    .param("t", tenantId).param("a", id).query((r2, n) -> {
                        JsonNode snap = readTree(r2.getString("rule_snapshot_json"));
                        Map<String, Object> rr = new LinkedHashMap<>();
                        rr.put("ruleId", Rows.uuid(r2, "rule_id"));
                        Map<String, Object> rs2 = new LinkedHashMap<>();
                        for (String f : List.of("category", "country", "employeeRole", "orgUnitId")) {
                            rs2.put(f, snap.hasNonNull(f) ? snap.get(f).asText() : null);
                        }
                        rr.put("ruleSnapshot", rs2);
                        String lc = r2.getString("limit_currency").trim();
                        String ec = r2.getString("expense_currency").trim();
                        rr.put("limit", Map.of("amount", currencies.format(r2.getBigDecimal("limit_amount"), lc), "currency", lc));
                        rr.put("expenseAmount", Map.of("amount", currencies.format(r2.getBigDecimal("evaluated_amount"), ec), "currency", ec));
                        rr.put("outcome", r2.getString("outcome"));
                        rr.put("excess", r2.getBigDecimal("excess_amount") == null ? null
                                : Map.of("amount", currencies.format(r2.getBigDecimal("excess_amount"), ec), "currency", ec));
                        return rr;
                    }).list());
            m.put("evaluatedAt", Wire.ts(Rows.ts(rs, "evaluated_at")));
            return m;
        }).optional().orElse(null);
    }

    public Map<String, Object> duplicateView(UUID tenantId, UUID revisionId) {
        return jdbc.sql("SELECT id, status FROM duplicate_assessment WHERE tenant_id = :t AND revision_id = :r")
                .param("t", tenantId).param("r", revisionId).query((rs, i) -> {
                    UUID id = Rows.uuid(rs, "id");
                    List<Map<String, Object>> matches = jdbc.sql("""
                                    SELECT dm.matched_expense_id, r.revision_no, dm.match_type FROM duplicate_match dm
                                    JOIN expense_revision r ON r.tenant_id = dm.tenant_id AND r.id = dm.matched_revision_id
                                    WHERE dm.tenant_id = :t AND dm.assessment_id = :a ORDER BY r.submitted_at DESC""")
                            .param("t", tenantId).param("a", id).query((r2, n) -> {
                                Map<String, Object> x = new LinkedHashMap<>();
                                x.put("expenseId", Rows.uuid(r2, "matched_expense_id"));
                                x.put("revisionNo", r2.getInt("revision_no"));
                                x.put("matchType", r2.getString("match_type"));
                                return x;
                            }).list();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", id);
                    m.put("status", rs.getString("status"));
                    m.put("matchType", matches.isEmpty() ? null : "EXACT_BASELINE");
                    m.put("matches", matches);
                    return m;
                }).optional().orElse(null);
    }

    /** Submit/replay shape: the duplicate status without the matches (they reference other expenses, HC7). */
    public Map<String, Object> duplicateSummary(UUID tenantId, UUID revisionId) {
        Map<String, Object> d = duplicateView(tenantId, revisionId);
        d.put("matches", List.of());
        d.put("matchType", null);
        return d;
    }

    public static Map<String, Object> mlView(MlAssessmentView v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.id());
        m.put("status", v.status());
        m.put("score", v.score());
        m.put("riskLevel", v.riskLevel());
        m.put("threshold", v.threshold());
        m.put("qualified", v.qualified());
        m.put("qualifiers", List.of());
        m.put("modelVersion", v.modelVersion());
        m.put("errorCode", v.errorCode());
        m.put("generation", v.generation());
        m.put("isActive", true);
        m.put("attempts", List.of());
        m.put("completedAt", v.completedAt() == null ? null : v.completedAt().toString());
        return m;
    }

    private List<String> readArray(String s) {
        List<String> out = new ArrayList<>();
        readTree(s).forEach(n -> out.add(n.asText()));
        return out;
    }

    private JsonNode readTree(String s) {
        try {
            return json.readTree(s);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
