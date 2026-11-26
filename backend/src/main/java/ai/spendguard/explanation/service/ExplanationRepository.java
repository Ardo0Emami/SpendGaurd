package ai.spendguard.explanation.service;

import ai.spendguard.assessment.MlAssessmentQuery;
import ai.spendguard.assessment.MlAssessmentQuery.MlAssessmentView;
import ai.spendguard.explanation.core.EvidenceInput;
import ai.spendguard.explanation.core.EvidenceInput.Duplicate;
import ai.spendguard.explanation.core.EvidenceInput.Expense;
import ai.spendguard.explanation.core.EvidenceInput.Match;
import ai.spendguard.explanation.core.EvidenceInput.Ml;
import ai.spendguard.explanation.core.EvidenceInput.Policy;
import ai.spendguard.explanation.core.EvidenceInput.Rule;
import ai.spendguard.explanation.core.EvidenceInput.Signal;
import ai.spendguard.shared.security.AppRole;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Tenant-scoped reads of the persisted assessments and insert-only access to {@code explanation} (09 section 8). */
@Repository
class ExplanationRepository {

    record Scope(UUID expenseId, UUID ownerUserId, Integer lastSubmittedRevisionNo) {}

    record RevisionRow(UUID id, int revisionNo) {}

    record Row(UUID id, UUID tenantId, UUID expenseId, UUID revisionId, int revisionNo, String status, String snapshotJson, String snapshotHash,
               String promptVersion, String templateVersion, String promptSha256, String provider, String modelId, String outputJson,
               String validationReportJson, String reasonsJson, String errorCode, Integer latencyMs, Integer inputTokens,
               Integer outputTokens, UUID requestedByMembershipId, LocalDateTime createdAt) {}

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcClient jdbc;
    private final ObjectProvider<MlAssessmentQuery> ml;

    ExplanationRepository(JdbcClient jdbc, ObjectProvider<MlAssessmentQuery> ml) {
        this.jdbc = jdbc;
        this.ml = ml;
    }

    // ------------------------------------------------------------------ scope

    Optional<Scope> scope(UUID tenantId, UUID expenseId) {
        return jdbc.sql("""
                SELECT e.id, m.user_id, e.last_submitted_revision_no
                FROM expense e JOIN membership m ON m.tenant_id = e.tenant_id AND m.id = e.employee_membership_id
                WHERE e.tenant_id = :t AND e.id = :e
                """).param("t", tenantId).param("e", expenseId)
                .query((rs, i) -> new Scope(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), (Integer) rs.getObject(3)))
                .optional();
    }

    /** A submitted (frozen) revision only; drafts are not visible to this module. */
    Optional<RevisionRow> revision(UUID tenantId, UUID expenseId, int revisionNo) {
        return jdbc.sql("""
                SELECT id, revision_no FROM expense_revision
                WHERE tenant_id = :t AND expense_id = :e AND revision_no = :n AND submitted_at IS NOT NULL
                """).param("t", tenantId).param("e", expenseId).param("n", revisionNo)
                .query((rs, i) -> new RevisionRow(rs.getObject(1, UUID.class), rs.getInt(2))).optional();
    }

    String tenantSlug(UUID tenantId) {
        return jdbc.sql("SELECT slug FROM tenant WHERE id = :t").param("t", tenantId).query(String.class).single();
    }

    // --------------------------------------------------------------- evidence

    EvidenceInput loadEvidence(UUID tenantId, UUID expenseId, RevisionRow rev) {
        Expense expense = jdbc.sql("""
                SELECT r.amount, r.currency, c.minor_units, r.category_code, r.transaction_date, r.country, r.employee_role_code,
                       r.merchant, r.description
                FROM expense_revision r JOIN currency c ON c.code = r.currency
                WHERE r.tenant_id = :t AND r.id = :r
                """).param("t", tenantId).param("r", rev.id())
                .query((rs, i) -> new Expense(rs.getBigDecimal(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                        rs.getObject(5, LocalDate.class), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)))
                .single();
        return new EvidenceInput(expense, rev.revisionNo(), Math.max(0, rev.revisionNo() - 1), policy(tenantId, rev.id()),
                duplicate(tenantId, rev.id()), mlEvidence(tenantId, rev.id()));
    }

    private Policy policy(UUID tenantId, UUID revisionId) {
        var head = jdbc.sql("""
                SELECT id, overall_result, incomplete, reasons_json, context_json, engine_version
                FROM policy_assessment WHERE tenant_id = :t AND revision_id = :r
                """).param("t", tenantId).param("r", revisionId)
                .query((rs, i) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3), rs.getString(4),
                        rs.getString(5), rs.getString(6)}).optional();
        if (head.isEmpty()) {
            return null;
        }
        Object[] h = head.get();
        List<String> reasons = new ArrayList<>();
        JsonNode rj = json((String) h[3]);
        if (rj != null) {
            rj.forEach(x -> reasons.add(x.isObject() ? x.path("code").asText() : x.asText()));
        }
        String label = "engine " + h[5];
        JsonNode ctx = json((String) h[4]);
        if (ctx != null && ctx.path("versions").isArray() && ctx.get("versions").size() > 0) {
            JsonNode v = ctx.get("versions").get(0);
            label = "v" + v.path("versionNo").asText("?") + " (effective " + v.path("effectiveFrom").asText("unknown") + ")";
        }
        List<Rule> rules = jdbc.sql("""
                SELECT rr.outcome, rr.limit_amount, rr.limit_currency, rr.rule_snapshot_json, c.minor_units
                FROM policy_assessment_rule_result rr JOIN currency c ON c.code = rr.limit_currency
                WHERE rr.tenant_id = :t AND rr.assessment_id = :a
                """).param("t", tenantId).param("a", h[0]).query((rs, i) -> {
            JsonNode s = json(rs.getString(4));
            String category = text(s, "category", "categoryCode");
            String country = text(s, "country", "countryCode");
            String role = text(s, "employeeRole", "roleCode");
            String scope = (country == null ? "any country" : "country " + country) + " / " + (role == null ? "any role" : "role " + role);
            return new Rule(category, text(s, "name"), scope, rs.getBigDecimal(2), rs.getString(3), rs.getInt(5), rs.getString(1));
        }).list();
        return new Policy((String) h[1], (Boolean) h[2], reasons, label, rules);
    }

    private Duplicate duplicate(UUID tenantId, UUID revisionId) {
        var head = jdbc.sql("SELECT id, status FROM duplicate_assessment WHERE tenant_id = :t AND revision_id = :r")
                .param("t", tenantId).param("r", revisionId)
                .query((rs, i) -> new Object[] {rs.getObject(1, UUID.class), rs.getString(2)}).optional();
        if (head.isEmpty()) {
            return null;
        }
        List<Match> matches = jdbc.sql("""
                SELECT r.transaction_date, r.amount, r.currency, c.minor_units, r.submitted_at, m.match_type
                FROM duplicate_match m
                JOIN expense_revision r ON r.tenant_id = m.tenant_id AND r.id = m.matched_revision_id
                JOIN currency c ON c.code = r.currency
                WHERE m.tenant_id = :t AND m.assessment_id = :a
                """).param("t", tenantId).param("a", head.get()[0])
                .query((rs, i) -> new Match(rs.getObject(1, LocalDate.class), rs.getBigDecimal(2), rs.getString(3), rs.getInt(4),
                        rs.getObject(5, LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getString(6))).list();
        return new Duplicate((String) head.get()[1], matches);
    }

    private Ml mlEvidence(UUID tenantId, UUID revisionId) {
        MlAssessmentQuery q = ml.getIfAvailable();
        if (q == null) {
            return null;
        }
        Optional<MlAssessmentView> view = q.activeForRevision(tenantId, revisionId);
        if (view.isEmpty()) {
            return null;
        }
        MlAssessmentView v = view.get();
        List<String> qualifiers = new ArrayList<>();
        List<Signal> signals = new ArrayList<>();
        if ("SUCCEEDED".equals(v.status())) {
            var row = jdbc.sql("SELECT qualifiers_json, signals_json FROM ml_assessment WHERE tenant_id = :t AND id = :id")
                    .param("t", tenantId).param("id", v.id())
                    .query((rs, i) -> new String[] {rs.getString(1), rs.getString(2)}).optional();
            if (row.isPresent()) {
                JsonNode qj = json(row.get()[0]);
                if (qj != null) {
                    qj.forEach(x -> qualifiers.add(x.isObject() ? x.path("code").asText() : x.asText()));
                }
                JsonNode sj = json(row.get()[1]);
                JsonNode arr = sj == null ? null : sj.isArray() ? sj : sj.get("signals");
                if (arr != null && arr.isArray()) {
                    arr.forEach(x -> signals.add(new Signal(x.path("group").asText(), x.path("observations"), x.path("inference").asText(""))));
                }
            }
        }
        return new Ml(v.status(), v.errorCode(), v.score(), v.threshold(), v.riskLevel(), v.modelVersion(), qualifiers, signals);
    }

    private static JsonNode json(String s) {
        try {
            return s == null ? null : MAPPER.readTree(s);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static String text(JsonNode n, String... names) {
        if (n == null) {
            return null;
        }
        for (String name : names) {
            if (n.hasNonNull(name) && !n.get(name).asText().isBlank()) {
                return n.get(name).asText();
            }
        }
        return null;
    }

    // ------------------------------------------------------------ explanation

    private static final String COLS = """
            id, tenant_id, expense_id, revision_id, revision_no, status, evidence_snapshot_json, evidence_snapshot_hash, prompt_version,
            template_version, prompt_sha256, provider, model_id, output_json, validation_report_json, reasons_json, error_code,
            latency_ms, input_tokens, output_tokens, requested_by_membership_id, created_at""";

    private static Row row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class), rs.getObject("expense_id", UUID.class),
                rs.getObject("revision_id", UUID.class), rs.getInt("revision_no"), rs.getString("status"),
                rs.getString("evidence_snapshot_json"), rs.getString("evidence_snapshot_hash").trim(), rs.getString("prompt_version"),
                rs.getString("template_version"), rs.getString("prompt_sha256").trim(), rs.getString("provider"), rs.getString("model_id"),
                rs.getString("output_json"), rs.getString("validation_report_json"), rs.getString("reasons_json"), rs.getString("error_code"),
                (Integer) rs.getObject("latency_ms"), (Integer) rs.getObject("input_tokens"), (Integer) rs.getObject("output_tokens"),
                rs.getObject("requested_by_membership_id", UUID.class), rs.getObject("created_at", LocalDateTime.class));
    }

    void insert(Row r) {
        jdbc.sql("""
                INSERT INTO explanation (id, tenant_id, expense_id, revision_id, revision_no, status, evidence_snapshot_json,
                    evidence_snapshot_hash, prompt_version, template_version, prompt_sha256, provider, model_id, output_json,
                    validation_report_json, reasons_json, error_code, latency_ms, input_tokens, output_tokens,
                    requested_by_membership_id, created_at)
                VALUES (:id, :t, :e, :rid, :rn, :st, :snap, :hash, :pv, :tv, :sha, :prov, :model, :out, :val, :reasons, :err, :lat, :it, :ot,
                        :by, :at)
                """).param("id", r.id()).param("t", r.tenantId()).param("e", r.expenseId()).param("rid", r.revisionId())
                .param("rn", r.revisionNo()).param("st", r.status()).param("snap", r.snapshotJson()).param("hash", r.snapshotHash())
                .param("pv", r.promptVersion()).param("tv", r.templateVersion()).param("sha", r.promptSha256())
                .param("prov", r.provider()).param("model", r.modelId()).param("out", r.outputJson())
                .param("val", r.validationReportJson()).param("reasons", r.reasonsJson()).param("err", r.errorCode())
                .param("lat", r.latencyMs()).param("it", r.inputTokens()).param("ot", r.outputTokens())
                .param("by", r.requestedByMembershipId()).param("at", r.createdAt()).update();
    }

    Optional<Row> findCached(UUID tenantId, UUID expenseId, int revisionNo, String hash, String promptVersion, String provider, String model) {
        if (model == null) {
            return Optional.empty(); // the disabled provider has no model and nothing to cache
        }
        return jdbc.sql("SELECT TOP 1 " + COLS + """
                 FROM explanation
                WHERE tenant_id = :t AND expense_id = :e AND revision_no = :n AND status = 'GENERATED' AND evidence_snapshot_hash = :h
                  AND prompt_version = :pv AND provider = :p
                  AND (model_id = :m OR model_id LIKE :m + '-%')
                ORDER BY created_at DESC, id DESC
                """).param("t", tenantId).param("e", expenseId).param("n", revisionNo).param("h", hash).param("pv", promptVersion)
                .param("p", provider).param("m", model).query(ExplanationRepository::row).optional();
    }

    List<Row> list(UUID tenantId, UUID expenseId, int revisionNo) {
        return jdbc.sql("SELECT " + COLS + " FROM explanation WHERE tenant_id = :t AND expense_id = :e AND revision_no = :n "
                + "ORDER BY created_at DESC, id DESC").param("t", tenantId).param("e", expenseId).param("n", revisionNo)
                .query(ExplanationRepository::row).list();
    }

    Optional<Row> get(UUID tenantId, UUID id) {
        return jdbc.sql("SELECT " + COLS + " FROM explanation WHERE tenant_id = :t AND id = :id").param("t", tenantId).param("id", id)
                .query(ExplanationRepository::row).optional();
    }

    Optional<Row> latestGenerated(UUID tenantId, UUID expenseId, int revisionNo) {
        return jdbc.sql("SELECT TOP 1 " + COLS + " FROM explanation WHERE tenant_id = :t AND expense_id = :e AND revision_no = :n "
                + "AND status = 'GENERATED' ORDER BY created_at DESC, id DESC").param("t", tenantId).param("e", expenseId)
                .param("n", revisionNo).query(ExplanationRepository::row).optional();
    }

    long tokensSince(UUID tenantId, LocalDateTime since) {
        return jdbc.sql("SELECT COALESCE(SUM(CAST(COALESCE(input_tokens, 0) AS BIGINT) + COALESCE(output_tokens, 0)), 0) FROM explanation "
                + "WHERE tenant_id = :t AND created_at >= :s").param("t", tenantId).param("s", since).query(Long.class).single();
    }

    // ----------------------------------------------------------------- access

    enum Access { OK, TENANT_NOT_ACTIVE, MEMBERSHIP_GONE, PERMISSION_LOST }

    /** D15: the facts the final transaction re-reads: tenant ACTIVE, membership ACTIVE, role-derived permission. */
    Access recheckAccess(UUID tenantId, UUID membershipId, ai.spendguard.shared.security.Permission permission) {
        String tenantStatus = jdbc.sql("SELECT status FROM tenant WHERE id = :t").param("t", tenantId).query(String.class).optional().orElse(null);
        if (!"ACTIVE".equals(tenantStatus)) {
            return Access.TENANT_NOT_ACTIVE;
        }
        String ms = jdbc.sql("SELECT status FROM membership WHERE tenant_id = :t AND id = :m").param("t", tenantId).param("m", membershipId)
                .query(String.class).optional().orElse(null);
        if (!"ACTIVE".equals(ms)) {
            return Access.MEMBERSHIP_GONE;
        }
        Set<AppRole> roles = EnumSet.noneOf(AppRole.class);
        jdbc.sql("SELECT role FROM membership_role WHERE tenant_id = :t AND membership_id = :m").param("t", tenantId)
                .param("m", membershipId).query(String.class).list().forEach(r -> roles.add(AppRole.valueOf(r)));
        return permission.grantedTo(roles) ? Access.OK : Access.PERMISSION_LOST;
    }
}
