package ai.spendguard.review.internal;

import ai.spendguard.assessment.AssessmentQueryService;
import ai.spendguard.assessment.AssessmentQueryService.Evidence;
import ai.spendguard.expense.ExpenseLookup;
import ai.spendguard.expense.ExpenseLookup.ExpenseHeader;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.money.CurrencyCatalog;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.CursorCodec;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.PageResponse;
import ai.spendguard.shared.web.Params;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Review queue, decision list and the workflow history read model (Doc/07 section 10, Doc/10 sections 3.7 and 4.6). */
@Service
class ReviewQueryService {

    record QueueFilter(List<String> status, String category, String from, String to, Boolean hasViolation, Boolean possibleDuplicate,
                       String riskLevel, String mlStatus, String employeeMembershipId, String amountMin, String amountMax, Integer page,
                       Integer size, String sort) {}

    private final JdbcClient jdbc;
    private final ExpenseLookup lookup;
    private final AssessmentQueryService assessments;
    private final CurrencyCatalog currencies;
    private final CursorCodec cursors;
    private final ObjectMapper json;

    ReviewQueryService(JdbcClient jdbc, ExpenseLookup lookup, AssessmentQueryService assessments, CurrencyCatalog currencies,
                       CursorCodec cursors, ObjectMapper json) {
        this.jdbc = jdbc;
        this.lookup = lookup;
        this.assessments = assessments;
        this.currencies = currencies;
        this.cursors = cursors;
        this.json = json;
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }

    // ------------------------------------------------------------------------------------------------------ queue

    PageResponse<Map<String, Object>> queue(TenantContext ctx, QueueFilter f) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("t", ctx.tenantId());
        p.put("uid", ctx.userId());
        List<String> statuses = f.status().isEmpty() ? List.of("SUBMITTED") : f.status();
        StringBuilder w = new StringBuilder(" WHERE e.tenant_id = :t AND e.status IN (:statuses) AND (m.user_id IS NULL OR m.user_id <> :uid)");
        p.put("statuses", statuses);
        if (f.category() != null) {
            w.append(" AND r.category_code = :cat");
            p.put("cat", f.category());
        }
        if (f.from() != null) {
            w.append(" AND r.transaction_date >= :from");
            p.put("from", date(f.from()));
        }
        if (f.to() != null) {
            w.append(" AND r.transaction_date <= :to");
            p.put("to", date(f.to()));
        }
        if (Boolean.TRUE.equals(f.hasViolation())) {
            w.append(" AND pa.overall_result = 'VIOLATION'");
        }
        if (Boolean.TRUE.equals(f.possibleDuplicate())) {
            w.append(" AND da.status = 'POSSIBLE_DUPLICATE'");
        }
        if (f.riskLevel() != null) {
            w.append(" AND ml.risk_level = :risk");
            p.put("risk", f.riskLevel());
        }
        if (f.mlStatus() != null) {
            w.append(" AND ml.status = :mls");
            p.put("mls", f.mlStatus());
        }
        if (f.employeeMembershipId() != null) {
            w.append(" AND e.employee_membership_id = :emp");
            UUID emp = Params.uuidOrNull(f.employeeMembershipId());
            p.put("emp", emp == null ? new UUID(0, 0) : emp);
        }
        if (f.amountMin() != null) {
            w.append(" AND r.amount >= :amin");
            p.put("amin", decimal(f.amountMin()));
        }
        if (f.amountMax() != null) {
            w.append(" AND r.amount <= :amax");
            p.put("amax", decimal(f.amountMax()));
        }
        String from = """
                 FROM expense e
                 JOIN expense_revision r ON r.tenant_id = e.tenant_id AND r.expense_id = e.id AND r.revision_no = e.last_submitted_revision_no
                 JOIN membership m ON m.tenant_id = e.tenant_id AND m.id = e.employee_membership_id
                 LEFT JOIN user_account u ON u.id = m.user_id
                 LEFT JOIN policy_assessment pa ON pa.tenant_id = r.tenant_id AND pa.revision_id = r.id
                 LEFT JOIN duplicate_assessment da ON da.tenant_id = r.tenant_id AND da.revision_id = r.id
                 LEFT JOIN ml_assessment ml ON ml.tenant_id = r.tenant_id AND ml.revision_id = r.id AND ml.is_active = 1
                """;
        int page = Params.page(f.page());
        int size = Params.size(f.size());
        String order = Params.orderBy(f.sort(), Map.of("submittedAt", "e.last_submitted_at", "amount", "r.amount",
                "transactionDate", "r.transaction_date", "riskScore", "ml.score"), "e.last_submitted_at ASC") + ", e.id";
        long total = bind(jdbc.sql("SELECT COUNT(*)" + from + w), p).query(Long.class).single();
        List<Map<String, Object>> items = bind(jdbc.sql("""
                        SELECT e.id, e.status, e.row_version, e.last_submitted_revision_no, e.last_submitted_at, e.updated_at, e.employee_membership_id,
                               u.display_name, r.transaction_date, r.category_code, r.merchant, r.amount, r.currency, r.country,
                               pa.overall_result, pa.incomplete, da.status AS dup_status, ml.status AS ml_status, ml.risk_level, ml.score"""
                + from + w + " ORDER BY " + order + " OFFSET :off ROWS FETCH NEXT :size ROWS ONLY"), p)
                .param("off", page * size).param("size", size).query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    String ccy = rs.getString("currency").trim();
                    m.put("id", Rows.uuid(rs, "id"));
                    m.put("status", rs.getString("status"));
                    m.put("version", Rows.rowVersion(rs, "row_version"));
                    m.put("currentRevisionNo", rs.getInt("last_submitted_revision_no"));
                    m.put("transactionDate", rs.getObject("transaction_date", LocalDate.class).toString());
                    m.put("category", rs.getString("category_code"));
                    m.put("merchant", rs.getString("merchant"));
                    m.put("amount", Map.of("amount", currencies.format(rs.getBigDecimal("amount"), ccy), "currency", ccy));
                    m.put("country", rs.getString("country").trim());
                    m.put("submittedAt", Wire.ts(Rows.ts(rs, "last_submitted_at")));
                    m.put("updatedAt", Wire.ts(Rows.ts(rs, "updated_at")));
                    Map<String, Object> emp = new LinkedHashMap<>();
                    emp.put("membershipId", Rows.uuid(rs, "employee_membership_id"));
                    emp.put("displayName", rs.getString("display_name") == null ? "" : rs.getString("display_name"));
                    m.put("employee", emp);
                    m.put("policy", Map.of("overall", rs.getString("overall_result"), "incomplete", rs.getBoolean("incomplete")));
                    m.put("duplicate", Map.of("status", rs.getString("dup_status")));
                    Map<String, Object> ml = new LinkedHashMap<>();
                    ml.put("status", rs.getString("ml_status") == null ? "PENDING" : rs.getString("ml_status"));
                    ml.put("riskLevel", rs.getString("risk_level"));
                    ml.put("score", rs.getBigDecimal("score"));
                    m.put("ml", ml);
                    return m;
                }).list();
        return PageResponse.of(items, page, size, total);
    }

    // ------------------------------------------------------------------------------------------------------ decisions

    List<Map<String, Object>> decisions(TenantContext ctx, UUID expenseId) {
        ExpenseHeader h = lookup.find(ctx.tenantId(), expenseId).orElseThrow(ReviewQueryService::notFound);
        boolean owner = h.ownerMembershipId().equals(ctx.membershipId());
        if (!owner && (h.status().equals("DRAFT") || !ctx.has(Permission.EXPENSE_READ_ANY))) {
            throw notFound();
        }
        return jdbc.sql("""
                        SELECT d.id, d.revision_no, d.decision, d.reason, d.decided_at, d.required_signals_json, d.acknowledged_signals_json,
                               d.observed_evidence_json, d.reviewer_membership_id, u.display_name
                        FROM review_decision d JOIN membership m ON m.tenant_id = d.tenant_id AND m.id = d.reviewer_membership_id
                        LEFT JOIN user_account u ON u.id = m.user_id
                        WHERE d.tenant_id = :t AND d.expense_id = :e ORDER BY d.revision_no
                        """).param("t", ctx.tenantId()).param("e", expenseId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", Rows.uuid(rs, "id"));
            m.put("expenseId", expenseId);
            m.put("revisionNo", rs.getInt("revision_no"));
            m.put("decision", rs.getString("decision"));
            m.put("reason", rs.getString("reason"));
            m.put("decidedAt", Wire.ts(Rows.ts(rs, "decided_at")));
            m.put("decidedBy", Map.of("displayName", rs.getString("display_name") == null ? "" : rs.getString("display_name")));
            if (!owner) { // HC7: the owner sees the decision and its reason only
                m.put("decidedBy", Map.of("membershipId", Rows.uuid(rs, "reviewer_membership_id"),
                        "displayName", rs.getString("display_name") == null ? "" : rs.getString("display_name")));
                m.put("requiredAcknowledgements", parse(rs.getString("required_signals_json")));
                m.put("acknowledgedSignals", parse(rs.getString("acknowledged_signals_json")));
                m.put("observedEvidence", parse(rs.getString("observed_evidence_json")));
            }
            return m;
        }).list();
    }

    // ------------------------------------------------------------------------------------------------------ history

    private record Entry(LocalDateTime at, Map<String, Object> body) {}

    Map<String, Object> history(TenantContext ctx, UUID expenseId, String cursor, Integer limit) {
        boolean reviewerView = ctx.has(Permission.HISTORY_READ);
        ExpenseHeader h = lookup.find(ctx.tenantId(), expenseId).orElseThrow(ReviewQueryService::notFound);
        boolean owner = h.ownerMembershipId().equals(ctx.membershipId());
        if (owner) {
            reviewerView = false; // HC1/HC7: on their own expense everyone gets the employee view
        } else if (!reviewerView || h.status().equals("DRAFT")) {
            throw notFound();
        }
        String ownerName = h.ownerDisplayName() == null ? "" : h.ownerDisplayName();
        List<Entry> entries = new ArrayList<>();
        List<Object[]> revs = jdbc.sql("""
                        SELECT id, revision_no, submitted_at, clarification_response FROM expense_revision
                        WHERE tenant_id = :t AND expense_id = :e AND submitted_at IS NOT NULL ORDER BY revision_no
                        """).param("t", ctx.tenantId()).param("e", expenseId)
                .query((rs, i) -> new Object[]{Rows.uuid(rs, "id"), rs.getInt("revision_no"), Rows.ts(rs, "submitted_at"),
                        rs.getString("clarification_response")}).list();
        for (Object[] r : revs) {
            int no = (Integer) r[1];
            LocalDateTime at = (LocalDateTime) r[2];
            Map<String, Object> submitted = entry(at, "REVISION_SUBMITTED", no, ownerName);
            if (reviewerView) {
                submitted.put("assessmentSummary", summary(ctx.tenantId(), (UUID) r[0]));
            }
            entries.add(new Entry(at, submitted));
            Map<String, Object> st = entry(at, "STATUS_CHANGED", no, ownerName);
            st.put("fromStatus", no == 1 ? "DRAFT" : "NEEDS_CLARIFICATION");
            st.put("toStatus", "SUBMITTED");
            entries.add(new Entry(at, st));
            if (r[3] != null) {
                Map<String, Object> msg = entry(at, "CLARIFICATION_MESSAGE", no, ownerName);
                msg.put("message", r[3]);
                entries.add(new Entry(at, msg));
            }
        }
        jdbc.sql("""
                        SELECT d.revision_no, d.decision, d.reason, d.decided_at, u.display_name FROM review_decision d
                        JOIN membership m ON m.tenant_id = d.tenant_id AND m.id = d.reviewer_membership_id
                        LEFT JOIN user_account u ON u.id = m.user_id
                        WHERE d.tenant_id = :t AND d.expense_id = :e ORDER BY d.revision_no
                        """).param("t", ctx.tenantId()).param("e", expenseId).query((rs, i) -> {
            LocalDateTime at = Rows.ts(rs, "decided_at");
            String who = rs.getString("display_name") == null ? "" : rs.getString("display_name");
            int no = rs.getInt("revision_no");
            String decision = rs.getString("decision");
            Map<String, Object> d = entry(at, "DECISION", no, who);
            d.put("decision", decision);
            d.put("reason", rs.getString("reason"));
            entries.add(new Entry(at, d));
            Map<String, Object> st = entry(at, "STATUS_CHANGED", no, who);
            st.put("fromStatus", "SUBMITTED");
            st.put("toStatus", switch (decision) {
                case "APPROVE" -> "APPROVED";
                case "REJECT" -> "REJECTED";
                default -> "NEEDS_CLARIFICATION";
            });
            entries.add(new Entry(at, st));
            if (decision.equals("REQUEST_CLARIFICATION")) {
                Map<String, Object> msg = entry(at, "CLARIFICATION_MESSAGE", no, who);
                msg.put("message", rs.getString("reason"));
                entries.add(new Entry(at, msg));
            }
            return null;
        }).list();
        entries.sort(Comparator.comparing(Entry::at)); // stable: submission entries precede decision entries of the same instant
        int from = cursor == null ? 0 : cursors.decode(cursor).intValue();
        int lim = Params.limit(limit, 50);
        int to = Math.min(entries.size(), from + lim);
        List<Map<String, Object>> items = entries.subList(Math.min(from, entries.size()), to).stream().map(Entry::body).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("nextCursor", to < entries.size() ? cursors.encode(to) : null);
        return out;
    }

    private Map<String, Object> summary(UUID tenantId, UUID revisionId) {
        Evidence e = assessments.evidence(tenantId, revisionId, false);
        Map<String, Object> m = new LinkedHashMap<>();
        if (e.policy() != null) {
            m.put("policy", Map.of("overall", e.policy().overall(), "incomplete", e.policy().incomplete()));
        }
        if (e.duplicate() != null) {
            m.put("duplicate", Map.of("status", e.duplicate().status()));
        }
        if (e.ml() != null) {
            Map<String, Object> ml = new LinkedHashMap<>();
            ml.put("status", e.ml().status());
            ml.put("riskLevel", e.ml().riskLevel());
            m.put("ml", ml);
        }
        return m;
    }

    private static Map<String, Object> entry(LocalDateTime at, String kind, int revisionNo, String actor) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("occurredAt", Wire.ts(at));
        m.put("kind", kind);
        m.put("revisionNo", revisionNo);
        m.put("actor", Map.of("displayName", actor));
        return m;
    }

    private Object parse(String s) {
        try {
            return json.readTree(s);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec s, Map<String, Object> p) {
        for (var e : p.entrySet()) {
            s = s.param(e.getKey(), e.getValue());
        }
        return s;
    }

    private static LocalDate date(String s) {
        try {
            return LocalDate.parse(s);
        } catch (java.time.format.DateTimeParseException e) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "Dates must be YYYY-MM-DD.");
        }
    }

    private static BigDecimal decimal(String s) {
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "Amounts must be decimal numbers.");
        }
    }
}
