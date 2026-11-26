package ai.spendguard.expense.internal;

import ai.spendguard.assessment.AssessmentQueryService;
import ai.spendguard.assessment.DeterministicAssessmentService;
import ai.spendguard.assessment.MerchantNormalizer;
import ai.spendguard.assessment.MlAssessmentQuery;
import ai.spendguard.assessment.MlAssessmentScheduler;
import ai.spendguard.assessment.RevisionSnapshot;
import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.expense.ExpenseLookup;
import ai.spendguard.expense.ExpenseLookup.ExpenseHeader;
import ai.spendguard.expense.internal.RevisionRepo.Fields;
import ai.spendguard.expense.internal.RevisionRepo.Rev;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.fault.FaultInjector;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.money.CurrencyCatalog;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Submit and resubmit (T3, T8; Doc/03 section 12). Runs inside the idempotency transaction: validation, freeze, deterministic
 * assessments, ML scheduling, state change and audit commit together or not at all (AC-04.2, AC-11.3).
 */
@Service
class SubmissionService {

    private final JdbcClient jdbc;
    private final ExpenseLookup lookup;
    private final RevisionRepo revisions;
    private final ExpenseValidator validator;
    private final ExpenseService expenses;
    private final DeterministicAssessmentService assessments;
    private final MlAssessmentScheduler scheduler;
    private final MlAssessmentQuery mlQuery;
    private final AssessmentQueryService views;
    private final AuditService audit;
    private final FaultInjector faults;
    private final IdGenerator ids;
    private final Clock clock;
    private final ObjectMapper json;
    private final CurrencyCatalog currencies;

    SubmissionService(JdbcClient jdbc, ExpenseLookup lookup, RevisionRepo revisions, ExpenseValidator validator, ExpenseService expenses,
                      DeterministicAssessmentService assessments, MlAssessmentScheduler scheduler, MlAssessmentQuery mlQuery,
                      AssessmentQueryService views, AuditService audit, FaultInjector faults, IdGenerator ids, Clock clock,
                      ObjectMapper json, CurrencyCatalog currencies) {
        this.jdbc = jdbc;
        this.lookup = lookup;
        this.revisions = revisions;
        this.validator = validator;
        this.expenses = expenses;
        this.assessments = assessments;
        this.scheduler = scheduler;
        this.mlQuery = mlQuery;
        this.views = views;
        this.audit = audit;
        this.faults = faults;
        this.ids = ids;
        this.clock = clock;
        this.json = json;
        this.currencies = currencies;
    }

    Map<String, Object> submit(TenantContext ctx, UUID expenseId, String expectedVersion, String clarificationRaw, String keyHash) {
        ExpenseHeader h = expenses.owned(ctx, expenseId);
        if (!h.version().equals(expectedVersion)) {
            throw ExpenseService.stale(h.version());
        }
        boolean resubmit = h.status().equals("NEEDS_CLARIFICATION");
        if (!resubmit && !h.status().equals("DRAFT")) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "Only a draft or an expense awaiting clarification can be submitted.");
        }
        String clarification = clarificationRaw == null || clarificationRaw.isBlank() ? null : clarificationRaw.strip();
        if (clarification != null && clarification.length() > 2000) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("clarificationResponse", "TOO_LONG", "The response is limited to 2000 characters.")), Map.of());
        }
        LocalDateTime now = Wire.utc(clock);
        Rev open = revisions.open(ctx.tenantId(), expenseId).orElse(null);
        Rev previous = resubmit ? revisions.byNo(ctx.tenantId(), expenseId, h.lastSubmittedRevisionNo()).orElseThrow(ExpenseService::notFound) : null;
        if (open == null) {
            if (!resubmit || clarification == null) {
                throw new ApiException(ErrorCode.NO_CHANGES_ON_RESUBMIT, "Change the expense or provide a clarification response before resubmitting.");
            }
            UUID id = ids.newId();
            revisions.insert(id, ctx.tenantId(), expenseId, ctx.membershipId(), previous.no() + 1, previous.f(), now);
            open = revisions.open(ctx.tenantId(), expenseId).orElseThrow();
        }
        // full validation of the working revision: nothing is persisted when it fails (AC-04.2)
        Fields stored = open.f();
        Fields f = new Fields(stored.date(), stored.category(), stored.merchant(),
                stored.merchant() == null ? null : MerchantNormalizer.normalize(stored.merchant()).orElse(null), stored.amount(),
                stored.currency(), stored.country(), stored.description(), stored.receiptRef());
        List<FieldError> errors = new ArrayList<>();
        validator.check(ctx.tenantId(), f, true, expenses.today(ctx), errors);
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        List<String> changedFields = resubmit ? ExpenseService.changed(previous.f(), f) : List.of();
        Boolean material = resubmit ? ExpenseService.material(previous.f(), f) : null;
        if (resubmit && changedFields.isEmpty() && clarification == null) {
            throw new ApiException(ErrorCode.NO_CHANGES_ON_RESUBMIT, "Change the expense or provide a clarification response before resubmitting.");
        }
        Object[] snap = jdbc.sql("SELECT org_unit_id, employee_role_code FROM membership WHERE tenant_id = :t AND id = :m")
                .param("t", ctx.tenantId()).param("m", h.ownerMembershipId())
                .query((rs, i) -> new Object[]{Rows.uuid(rs, "org_unit_id"), rs.getString("employee_role_code")}).single();
        UUID orgUnit = (UUID) snap[0];
        String role = (String) snap[1];

        int revNo = open.no();
        int rows = jdbc.sql("""
                        UPDATE expense SET status = 'SUBMITTED', current_revision_no = :no, last_submitted_revision_no = :no,
                            last_submitted_at = :now, updated_at = :now
                        WHERE tenant_id = :t AND id = :id AND row_version = :rv AND status = :status
                        """).param("no", revNo).param("now", now).param("t", ctx.tenantId()).param("id", expenseId)
                .param("rv", Rows.decodeRowVersion(expectedVersion)).param("status", h.status()).update();
        if (rows == 0 || !revisions.freeze(ctx.tenantId(), open.id(), f.merchantNorm(), orgUnit, role, resubmit ? clarification : null, material,
                resubmit ? write(changedFields) : null, now)) {
            throw ExpenseService.stale(null);
        }
        faults.hit(FaultInjector.AFTER_STATE_UPDATE);

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", "SUBMITTED");
        after.put("revisionNo", revNo);
        after.put("amount", currencies.format(f.amount(), f.currency()));
        after.put("currency", f.currency());
        after.put("category", f.category());
        after.put("merchant", f.merchant());
        after.put("transactionDate", f.date().toString());
        after.put("descriptionSha256", ExpenseService.descriptionDigest(f.description()));
        after.put("descriptionLength", f.description().length());
        after.put("idempotencyKeyHash", keyHash);
        if (resubmit) {
            after.put("changedFields", changedFields);
            after.put("materialChange", material);
        }
        audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPENSE", expenseId, resubmit ? "EXPENSE_RESUBMITTED" : "EXPENSE_SUBMITTED")
                .expense(expenseId, revNo).before(Map.of("status", h.status())).after(after));
        assessments.assessOnSubmit(new RevisionSnapshot(ctx.tenantId(), ctx.zone().getId(), expenseId, open.id(), revNo, h.ownerMembershipId(),
                orgUnit, role, f.date(), f.category(), f.merchantNorm(), f.amount(), f.currency(), f.country()), ctx.userId());
        scheduler.scheduleInitial(ctx.tenantId(), expenseId, open.id());

        faults.hit(FaultInjector.AFTER_AUDIT_INSERT);
        faults.armBeforeCommit();

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("expense", Map.of("id", expenseId, "status", "SUBMITTED", "version", lookup.find(ctx.tenantId(), expenseId).orElseThrow().version(),
                "currentRevisionNo", revNo));
        res.put("revisionNo", revNo);
        res.put("submittedAt", Wire.ts(now));
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("policy", views.policyView(ctx.tenantId(), open.id()));
        a.put("duplicate", views.duplicateSummary(ctx.tenantId(), open.id()));
        a.put("ml", mlQuery.activeForRevision(ctx.tenantId(), open.id()).map(AssessmentQueryService::mlView).orElse(null));
        res.put("assessments", a);
        return res;
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
