package ai.spendguard.review.internal;

import ai.spendguard.assessment.AssessmentQueryService;
import ai.spendguard.assessment.AssessmentQueryService.Evidence;
import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.expense.ExpenseLookup;
import ai.spendguard.expense.ExpenseLookup.ExpenseHeader;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Reviewer feedback (Doc/07 section 8, D17): immutable, identity (assessment, reviewer), independent of the decision (AC-06.7). */
@Service
class FeedbackService {

    record Item(String signal, String usefulness, String comment) {}

    private static final List<String> SIGNALS = List.of("POLICY", "DUPLICATE", "ML");
    private static final List<String> USEFULNESS = List.of("USEFUL", "NOT_USEFUL", "INCONCLUSIVE");

    private final JdbcClient jdbc;
    private final ExpenseLookup lookup;
    private final AssessmentQueryService assessments;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionTemplate tx;

    FeedbackService(JdbcClient jdbc, ExpenseLookup lookup, AssessmentQueryService assessments, AuditService audit, IdGenerator ids,
                    Clock clock, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.lookup = lookup;
        this.assessments = assessments;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.tx = new TransactionTemplate(tm);
    }

    List<Map<String, Object>> record(TenantContext ctx, UUID expenseId, int revisionNo, List<Item> items) {
        ExpenseHeader h = lookup.find(ctx.tenantId(), expenseId).filter(x -> !x.status().equals("DRAFT")).orElseThrow(ReviewQueryService::notFound);
        UUID revisionId = lookup.revisionId(ctx.tenantId(), expenseId, revisionNo, true).orElseThrow(ReviewQueryService::notFound);
        Authorizer.assertNotOwnExpense(ctx.userId(), h.ownerUserId());
        List<FieldError> errors = new ArrayList<>();
        if (items == null || items.isEmpty() || items.size() > 3) {
            errors.add(new FieldError("items", "OUT_OF_RANGE", "Provide between 1 and 3 feedback items."));
        } else {
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                if (it == null || it.signal() == null || !SIGNALS.contains(it.signal())) {
                    errors.add(new FieldError("items[" + i + "].signal", "INVALID_ENUM", "signal must be POLICY, DUPLICATE or ML."));
                }
                if (it == null || it.usefulness() == null || !USEFULNESS.contains(it.usefulness())) {
                    errors.add(new FieldError("items[" + i + "].usefulness", "INVALID_ENUM", "usefulness must be USEFUL, NOT_USEFUL or INCONCLUSIVE."));
                }
                if (it != null && it.comment() != null && it.comment().length() > 1000) {
                    errors.add(new FieldError("items[" + i + "].comment", "TOO_LONG", "The comment is limited to 1000 characters."));
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        return tx.execute(st -> {
            Evidence ev = assessments.evidence(ctx.tenantId(), revisionId, false);
            LocalDateTime now = Wire.utc(clock);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Item it : items) {
                UUID assessmentId = switch (it.signal()) {
                    case "POLICY" -> ev.policy().id();
                    case "DUPLICATE" -> ev.duplicate().id();
                    default -> ev.ml() == null ? null : ev.ml().id();
                };
                if (assessmentId == null) {
                    throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                            List.of(new FieldError("items", "UNKNOWN_REFERENCE", "There is no " + it.signal() + " assessment to give feedback on.")), Map.of());
                }
                String col = switch (it.signal()) {
                    case "POLICY" -> "policy_assessment_id";
                    case "DUPLICATE" -> "duplicate_assessment_id";
                    default -> "ml_assessment_id";
                };
                if (jdbc.sql("SELECT COUNT(*) FROM review_feedback WHERE " + col + " = :a AND reviewer_membership_id = :r")
                        .param("a", assessmentId).param("r", ctx.membershipId()).query(Integer.class).single() > 0) {
                    throw already();
                }
                UUID modelVersionId = it.signal().equals("ML") ? jdbc.sql("SELECT model_version_id FROM ml_assessment WHERE tenant_id = :t AND id = :id")
                        .param("t", ctx.tenantId()).param("id", assessmentId).query((rs, i) -> Rows.uuid(rs, "model_version_id")).optional().orElse(null) : null;
                UUID id = ids.newId();
                try {
                    jdbc.sql("INSERT INTO review_feedback (id, tenant_id, expense_id, revision_id, signal_type, usefulness, comment, " + col
                                    + ", model_version_id, reviewer_membership_id, created_at) VALUES (:id, :t, :e, :r, :sig, :use, :c, :a, :mv, :rev, :now)")
                            .param("id", id).param("t", ctx.tenantId()).param("e", expenseId).param("r", revisionId).param("sig", it.signal())
                            .param("use", it.usefulness()).param("c", it.comment()).param("a", assessmentId).param("mv", modelVersionId)
                            .param("rev", ctx.membershipId()).param("now", now).update();
                } catch (DuplicateKeyException e) {
                    throw already();
                }
                Map<String, Object> after = new LinkedHashMap<>();
                after.put("signal", it.signal());
                after.put("usefulness", it.usefulness());
                after.put("assessmentId", assessmentId.toString());
                after.put("modelVersion", it.signal().equals("ML") ? ev.ml().modelVersion() : null);
                audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "REVIEW_FEEDBACK", id, "REVIEW_FEEDBACK_RECORDED")
                        .expense(expenseId, revisionNo).after(after));
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("id", id);
                view.put("signal", it.signal());
                view.put("usefulness", it.usefulness());
                view.put("comment", it.comment());
                view.put("assessmentId", assessmentId);
                view.put("modelVersion", it.signal().equals("ML") ? ev.ml().modelVersion() : null);
                view.put("createdAt", Wire.ts(now));
                out.add(view);
            }
            return out;
        });
    }

    List<Map<String, Object>> list(TenantContext ctx, UUID expenseId, int revisionNo) {
        lookup.find(ctx.tenantId(), expenseId).filter(x -> !x.status().equals("DRAFT")).orElseThrow(ReviewQueryService::notFound);
        UUID revisionId = lookup.revisionId(ctx.tenantId(), expenseId, revisionNo, true).orElseThrow(ReviewQueryService::notFound);
        return jdbc.sql("""
                        SELECT f.id, f.signal_type, f.usefulness, f.comment, f.created_at, v.version, u.display_name
                        FROM review_feedback f
                        LEFT JOIN model_version v ON v.id = f.model_version_id
                        JOIN membership m ON m.tenant_id = f.tenant_id AND m.id = f.reviewer_membership_id
                        LEFT JOIN user_account u ON u.id = m.user_id
                        WHERE f.tenant_id = :t AND f.revision_id = :r ORDER BY f.created_at, f.id
                        """).param("t", ctx.tenantId()).param("r", revisionId).query((rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", Rows.uuid(rs, "id"));
            m.put("signal", rs.getString("signal_type"));
            m.put("usefulness", rs.getString("usefulness"));
            m.put("comment", rs.getString("comment"));
            m.put("modelVersion", rs.getString("version"));
            m.put("createdAt", Wire.ts(Rows.ts(rs, "created_at")));
            m.put("reviewer", Map.of("displayName", rs.getString("display_name") == null ? "" : rs.getString("display_name")));
            return m;
        }).list();
    }

    private static ApiException already() {
        return new ApiException(ErrorCode.FEEDBACK_ALREADY_RECORDED, "Feedback for this assessment was already recorded by you.");
    }

    static boolean canWrite(TenantContext ctx) {
        return ctx.has(Permission.FEEDBACK_WRITE);
    }
}
