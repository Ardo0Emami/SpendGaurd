package ai.spendguard.review.internal;

import ai.spendguard.assessment.AssessmentQueryService;
import ai.spendguard.assessment.AssessmentQueryService.Evidence;
import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.expense.ExpenseLookup;
import ai.spendguard.expense.ExpenseLookup.ExpenseHeader;
import ai.spendguard.expense.ExpenseStateTransitions;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.db.RevisionLock;
import ai.spendguard.shared.fault.FaultInjector;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.CurrentUser;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The decision protocol of Doc/07 section 4.2 / Doc/03 section 13: revision lock first, evidence token recheck, acknowledgements
 * computed under the lock, conditional expense update, immutable decision with the observed evidence, audit; all in one
 * transaction. Denials and conflicts are audited independently after the rollback (AC-11.4).
 */
@Service
class DecisionService {

    record Request(String decision, Integer revisionNo, String expectedVersion, String evidenceToken, String viewedExplanationId,
                   String reason, List<String> acknowledgedSignals, Map<String, String> assessmentRefs) {}

    private static final List<String> DECISIONS = List.of("APPROVE", "REJECT", "REQUEST_CLARIFICATION");

    private final JdbcClient jdbc;
    private final ExpenseLookup lookup;
    private final ExpenseStateTransitions transitions;
    private final AssessmentQueryService assessments;
    private final AuditService audit;
    private final FaultInjector faults;
    private final IdGenerator ids;
    private final Clock clock;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    DecisionService(JdbcClient jdbc, ExpenseLookup lookup, ExpenseStateTransitions transitions, AssessmentQueryService assessments,
                    AuditService audit, FaultInjector faults, IdGenerator ids, Clock clock, ObjectMapper json, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.lookup = lookup;
        this.transitions = transitions;
        this.assessments = assessments;
        this.audit = audit;
        this.faults = faults;
        this.ids = ids;
        this.clock = clock;
        this.json = json;
        this.tx = new TransactionTemplate(tm);
    }

    Map<String, Object> decide(TenantContext ctx, UUID expenseId, Request req) {
        ExpenseHeader h = lookup.find(ctx.tenantId(), expenseId).filter(x -> !x.status().equals("DRAFT"))
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found."));
        try {
            Authorizer.assertNotOwnExpense(ctx.userId(), h.ownerUserId());
        } catch (ApiException e) {
            audit.recordIndependent(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPENSE", expenseId, "DECISION_DENIED")
                    .expense(expenseId, h.currentRevisionNo()).outcome(AuditEntry.Outcome.DENIED)
                    .details(Map.of("attemptedDecision", String.valueOf(req.decision()), "denialReason", "SELF_REVIEW")));
            throw e;
        }
        try {
            return tx.execute(st -> doDecide(ctx, expenseId, req));
        } catch (ApiException e) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("attemptedDecision", req.decision());
            switch (e.code()) {
                case STALE_VERSION, REVISION_NOT_CURRENT, EVIDENCE_CHANGED -> {
                    d.put("expectedVersion", req.expectedVersion());
                    d.put("evidenceToken", req.evidenceToken());
                    d.put("currentEvidenceToken", e.extra().get("currentEvidenceToken"));
                    d.put("currentVersion", e.extra().get("currentVersion"));
                    audit.recordIndependent(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPENSE", expenseId, "DECISION_CONFLICT")
                            .expense(expenseId, req.revisionNo()).outcome(AuditEntry.Outcome.CONFLICT).details(d));
                }
                case ACKNOWLEDGEMENT_REQUIRED -> {
                    d.put("missingAcknowledgements", e.extra().get("missingAcknowledgements"));
                    audit.recordIndependent(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPENSE", expenseId, "ACKNOWLEDGEMENT_MISSING")
                            .expense(expenseId, req.revisionNo()).outcome(AuditEntry.Outcome.FAILURE).details(d));
                }
                default -> { }
            }
            throw e;
        }
    }

    private Map<String, Object> doDecide(TenantContext ctx, UUID expenseId, Request req) {
        List<FieldError> shape = new ArrayList<>();
        if (req.decision() == null || !DECISIONS.contains(req.decision())) {
            shape.add(new FieldError("decision", "INVALID_ENUM", "decision must be APPROVE, REJECT or REQUEST_CLARIFICATION."));
        }
        if (req.revisionNo() == null) {
            shape.add(new FieldError("revisionNo", "REQUIRED", "revisionNo is required."));
        }
        if (!shape.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", shape, Map.of());
        }
        UUID revisionId = lookup.revisionId(ctx.tenantId(), expenseId, req.revisionNo(), true).orElse(null);
        if (revisionId != null && !RevisionLock.lock(jdbc, ctx.tenantId(), revisionId)) { // D1: the first statement on decision data
            revisionId = null;
        }
        ExpenseHeader h = lookup.find(ctx.tenantId(), expenseId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found."));
        if (!h.version().equals(req.expectedVersion())) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The expected version is no longer current.", List.of(), Map.of("currentVersion", h.version()));
        }
        if (!h.status().equals("SUBMITTED")) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "The expense is not awaiting a decision.");
        }
        if (revisionId == null || req.revisionNo() != h.currentRevisionNo()) {
            throw new ApiException(ErrorCode.REVISION_NOT_CURRENT, "The revision is not the current one.");
        }
        List<FieldError> errors = new ArrayList<>();
        if (req.reason() == null || req.reason().isBlank()) {
            errors.add(new FieldError("reason", "REQUIRED", "A reason is required."));
        } else if (req.reason().length() > 2000) {
            errors.add(new FieldError("reason", "TOO_LONG", "The reason is limited to 2000 characters."));
        }
        List<String> ack = req.acknowledgedSignals() == null ? List.of() : req.acknowledgedSignals();
        if (!AcknowledgementPolicy.CODES.containsAll(ack)) {
            errors.add(new FieldError("acknowledgedSignals", "INVALID_ENUM", "Unknown acknowledgement code."));
        }
        UUID viewedExplanation = null;
        if (req.viewedExplanationId() != null) {
            viewedExplanation = ai.spendguard.shared.web.Params.uuidOrNull(req.viewedExplanationId());
            if (viewedExplanation == null || jdbc.sql("SELECT COUNT(*) FROM explanation WHERE tenant_id = :t AND id = :e AND revision_id = :r")
                    .param("t", ctx.tenantId()).param("e", viewedExplanation).param("r", revisionId).query(Integer.class).single() == 0) {
                errors.add(new FieldError("viewedExplanationId", "UNKNOWN_REFERENCE", "The explanation does not belong to this revision."));
            }
        }
        Evidence ev = assessments.evidence(ctx.tenantId(), revisionId, true);
        if (req.evidenceToken() == null || req.evidenceToken().isBlank()) {
            errors.add(new FieldError("evidenceToken", "REQUIRED", "evidenceToken is required."));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        if (!ev.token().equals(req.evidenceToken())) {
            throw new ApiException(ErrorCode.EVIDENCE_CHANGED, "The assessments changed since they were loaded.", List.of(),
                    Map.of("currentEvidenceToken", ev.token()));
        }
        if (req.assessmentRefs() != null && !refsMatch(req.assessmentRefs(), ev)) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("assessmentRefs", "INVALID_FORMAT", "assessmentRefs do not match the current assessments.")), Map.of());
        }
        List<String> required = AcknowledgementPolicy.required(ev.policy(), ev.duplicate(), ev.ml());
        boolean approve = req.decision().equals("APPROVE");
        if (approve && !ack.containsAll(required)) {
            List<String> missing = required.stream().filter(c -> !ack.contains(c)).toList();
            throw new ApiException(ErrorCode.ACKNOWLEDGEMENT_REQUIRED, "Every applicable concern must be acknowledged to approve.", List.of(),
                    Map.of("requiredAcknowledgements", required, "missingAcknowledgements", missing));
        }
        List<String> storedAck = approve ? ack.stream().distinct().toList() : List.of();

        String newStatus = switch (req.decision()) {
            case "APPROVE" -> "APPROVED";
            case "REJECT" -> "REJECTED";
            default -> "NEEDS_CLARIFICATION";
        };
        LocalDateTime now = Wire.utc(clock);
        transitions.applyDecision(ctx.tenantId(), expenseId, req.expectedVersion(), newStatus, now);
        faults.hit(FaultInjector.AFTER_STATE_UPDATE);

        Map<String, Object> observed = new LinkedHashMap<>();
        observed.put("evidenceToken", ev.token());
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(item(ev.policy().id(), "POLICY", ev.policy().overall(), null));
        list.add(item(ev.duplicate().id(), "DUPLICATE", ev.duplicate().status(), null));
        if (ev.ml() != null) {
            list.add(item(ev.ml().id(), "ML", ev.ml().status(), ev.ml().riskLevel()));
        }
        observed.put("assessments", list);
        observed.put("viewedExplanationId", viewedExplanation == null ? null : viewedExplanation.toString());

        UUID id = ids.newId();
        try {
            jdbc.sql("""
                            INSERT INTO review_decision (id, tenant_id, expense_id, revision_id, revision_no, decision, reason, required_signals_json,
                                acknowledged_signals_json, observed_evidence_json, policy_assessment_id, duplicate_assessment_id, ml_assessment_id,
                                reviewer_membership_id, decided_at)
                            VALUES (:id, :t, :e, :r, :no, :d, :reason, :req, :ack, :obs, :pa, :da, :ml, :rev, :now)
                            """).param("id", id).param("t", ctx.tenantId()).param("e", expenseId).param("r", revisionId).param("no", req.revisionNo())
                    .param("d", req.decision()).param("reason", req.reason().strip()).param("req", write(required)).param("ack", write(storedAck))
                    .param("obs", write(observed)).param("pa", ev.policy().id()).param("da", ev.duplicate().id())
                    .param("ml", ev.ml() == null ? null : ev.ml().id()).param("rev", ctx.membershipId()).param("now", now).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This revision already has a decision.");
        }
        faults.hit(FaultInjector.AFTER_DECISION_INSERT);

        String action = switch (req.decision()) {
            case "APPROVE" -> "EXPENSE_APPROVED";
            case "REJECT" -> "EXPENSE_REJECTED";
            default -> "CLARIFICATION_REQUESTED";
        };
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", newStatus);
        after.put("decision", req.decision());
        after.put("reason", req.reason().strip());
        after.put("revisionNo", req.revisionNo());
        after.put("requiredAcknowledgements", required);
        after.put("acknowledgedSignals", storedAck);
        after.put("observedEvidence", observed);
        audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPENSE", expenseId, action).expense(expenseId, req.revisionNo())
                .before(Map.of("status", "SUBMITTED")).after(after));
        faults.hit(FaultInjector.AFTER_AUDIT_INSERT);
        faults.armBeforeCommit();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("expenseId", expenseId);
        out.put("revisionNo", req.revisionNo());
        out.put("decision", req.decision());
        out.put("reason", req.reason().strip());
        out.put("requiredAcknowledgements", required);
        out.put("acknowledgedSignals", storedAck);
        out.put("decidedBy", Map.of("membershipId", ctx.membershipId(), "displayName", CurrentUser.current().displayName()));
        out.put("decidedAt", Wire.ts(now));
        out.put("policyAssessmentId", ev.policy().id());
        out.put("duplicateAssessmentId", ev.duplicate().id());
        out.put("mlAssessmentId", ev.ml() == null ? null : ev.ml().id());
        out.put("observedEvidence", observed);
        out.put("expense", Map.of("status", newStatus, "version", lookup.find(ctx.tenantId(), expenseId).orElseThrow().version()));
        return out;
    }

    private static boolean refsMatch(Map<String, String> refs, Evidence ev) {
        return same(refs.get("policyAssessmentId"), ev.policy().id()) && same(refs.get("duplicateAssessmentId"), ev.duplicate().id())
                && same(refs.get("mlAssessmentId"), ev.ml() == null ? null : ev.ml().id());
    }

    private static boolean same(String given, UUID current) {
        return given == null || (current != null && current.toString().equalsIgnoreCase(given));
    }

    private static Map<String, Object> item(UUID id, String type, String status, String risk) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("assessmentId", id.toString());
        m.put("type", type);
        m.put("status", status);
        m.put("riskLevel", risk);
        return m;
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
