package ai.spendguard.review.internal;

import ai.spendguard.assessment.AssessmentQueryService;
import ai.spendguard.expense.ExpenseLookup;
import ai.spendguard.expense.ExpenseLookup.ExpenseHeader;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.Params;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Review queue, decisions, feedback, workflow history and the policy/duplicate/bundle assessment reads (Doc/10 sections 3.5-3.7). */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
class ReviewController {

    record DecisionBody(@NotNull String decision, @NotNull Integer revisionNo, @NotBlank String expectedVersion, @NotBlank String evidenceToken,
                        String viewedExplanationId, String reason, List<String> acknowledgedSignals, Map<String, String> assessmentRefs) {}

    record FeedbackBody(@NotNull List<FeedbackService.Item> items) {}

    private final DecisionService decisions;
    private final ReviewQueryService queries;
    private final FeedbackService feedback;
    private final AssessmentQueryService assessments;
    private final ExpenseLookup lookup;
    private final Authorizer authz;

    ReviewController(DecisionService decisions, ReviewQueryService queries, FeedbackService feedback, AssessmentQueryService assessments,
                     ExpenseLookup lookup, Authorizer authz) {
        this.decisions = decisions;
        this.queries = queries;
        this.feedback = feedback;
        this.assessments = assessments;
        this.lookup = lookup;
        this.authz = authz;
    }

    @GetMapping("/review-queue")
    Object queue(HttpServletRequest req, @PathVariable String tenantId, @RequestParam(required = false) String status,
                 @RequestParam(required = false) String category, @RequestParam(required = false) String transactionDateFrom,
                 @RequestParam(required = false) String transactionDateTo, @RequestParam(required = false) Boolean hasViolation,
                 @RequestParam(required = false) Boolean possibleDuplicate, @RequestParam(required = false) String riskLevel,
                 @RequestParam(required = false) String mlStatus, @RequestParam(required = false) String employeeMembershipId,
                 @RequestParam(required = false) String amountMin, @RequestParam(required = false) String amountMax,
                 @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size,
                 @RequestParam(required = false) String sort, @RequestParam(required = false) String q) {
        Params.allowOnly(req, "status", "category", "transactionDateFrom", "transactionDateTo", "hasViolation", "possibleDuplicate", "riskLevel",
                "mlStatus", "employeeMembershipId", "amountMin", "amountMax", "page", "size", "sort", "q");
        TenantContext ctx = authz.require(Permission.REVIEW_QUEUE_VIEW);
        return queries.queue(ctx, new ReviewQueryService.QueueFilter(Params.csv(status), category, transactionDateFrom, transactionDateTo,
                hasViolation, possibleDuplicate, riskLevel, mlStatus, employeeMembershipId, amountMin, amountMax, page, size, sort));
    }

    @PostMapping("/expenses/{expenseId}/decisions")
    ResponseEntity<Map<String, Object>> decide(@PathVariable String tenantId, @PathVariable String expenseId, @Valid @RequestBody DecisionBody body) {
        TenantContext ctx = authz.require(Permission.REVIEW_DECIDE);
        Map<String, Object> d = decisions.decide(ctx, id(expenseId), new DecisionService.Request(body.decision(), body.revisionNo(),
                body.expectedVersion(), body.evidenceToken(), body.viewedExplanationId(), body.reason(), body.acknowledgedSignals(), body.assessmentRefs()));
        return ResponseEntity.created(URI.create("/api/v1/tenants/" + ctx.tenantId() + "/expenses/" + expenseId + "/decisions")).body(d);
    }

    @GetMapping("/expenses/{expenseId}/decisions")
    Map<String, Object> listDecisions(@PathVariable String tenantId, @PathVariable String expenseId) {
        TenantContext ctx = authz.require(Permission.DECISION_READ);
        return Map.of("items", queries.decisions(ctx, id(expenseId)));
    }

    @GetMapping("/expenses/{expenseId}/history")
    Map<String, Object> history(HttpServletRequest req, @PathVariable String tenantId, @PathVariable String expenseId,
                                @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit) {
        Params.allowOnly(req, "cursor", "limit");
        TenantContext ctx = TenantContext.current();
        if (!ctx.has(Permission.HISTORY_READ_OWN) && !ctx.has(Permission.HISTORY_READ)) {
            authz.require(Permission.HISTORY_READ); // AUDITOR / TENANT_ADMIN: 403 + audited denial
        }
        return queries.history(ctx, id(expenseId), cursor, limit);
    }

    @PostMapping("/expenses/{expenseId}/revisions/{revisionNo}/feedback")
    ResponseEntity<List<Map<String, Object>>> postFeedback(@PathVariable String tenantId, @PathVariable String expenseId,
                                                            @PathVariable String revisionNo, @Valid @RequestBody FeedbackBody body) {
        TenantContext ctx = authz.require(Permission.FEEDBACK_WRITE);
        List<Map<String, Object>> out = feedback.record(ctx, id(expenseId), no(revisionNo), body.items());
        return ResponseEntity.status(201).body(out);
    }

    @GetMapping("/expenses/{expenseId}/revisions/{revisionNo}/feedback")
    Map<String, Object> getFeedback(@PathVariable String tenantId, @PathVariable String expenseId, @PathVariable String revisionNo) {
        TenantContext ctx = authz.require(Permission.FEEDBACK_READ);
        return Map.of("items", feedback.list(ctx, id(expenseId), no(revisionNo)));
    }

    // ------------------------------------------------------------------------------------------------------ assessments

    @GetMapping("/expenses/{expenseId}/revisions/{revisionNo}/assessments")
    Map<String, Object> bundle(@PathVariable String tenantId, @PathVariable String expenseId, @PathVariable String revisionNo) {
        TenantContext ctx = TenantContext.current();
        Access a = access(ctx, id(expenseId), no(revisionNo), false);
        return assessments.bundle(ctx.tenantId(), a.revisionId(), a.owner());
    }

    @GetMapping("/expenses/{expenseId}/revisions/{revisionNo}/assessments/policy")
    Map<String, Object> policy(@PathVariable String tenantId, @PathVariable String expenseId, @PathVariable String revisionNo) {
        TenantContext ctx = TenantContext.current();
        Access a = access(ctx, id(expenseId), no(revisionNo), true);
        return assessments.policyView(ctx.tenantId(), a.revisionId());
    }

    @GetMapping("/expenses/{expenseId}/revisions/{revisionNo}/assessments/duplicate")
    Map<String, Object> duplicate(@PathVariable String tenantId, @PathVariable String expenseId, @PathVariable String revisionNo) {
        TenantContext ctx = TenantContext.current();
        Access a = access(ctx, id(expenseId), no(revisionNo), false);
        if (a.owner()) {
            authz.require(Permission.ASSESSMENT_READ); // HC7: employees never see duplicate matches
        }
        return assessments.duplicateView(ctx.tenantId(), a.revisionId());
    }

    private record Access(UUID revisionId, boolean owner) {}

    /** Visible-first: foreign or draft expenses are 404; then the permission of the read (403). */
    private Access access(TenantContext ctx, UUID expenseId, int revisionNo, boolean policyPart) {
        ExpenseHeader h = lookup.find(ctx.tenantId(), expenseId).orElseThrow(ReviewQueryService::notFound);
        boolean owner = h.ownerMembershipId().equals(ctx.membershipId());
        if (!owner && (h.status().equals("DRAFT") || !ctx.has(Permission.EXPENSE_READ_ANY))) {
            throw ReviewQueryService.notFound();
        }
        UUID revisionId = lookup.revisionId(ctx.tenantId(), expenseId, revisionNo, true).orElseThrow(ReviewQueryService::notFound);
        if (owner) {
            authz.require(Permission.ASSESSMENT_READ_OWN);
        } else {
            authz.require(Permission.ASSESSMENT_READ);
        }
        return new Access(revisionId, owner);
    }

    private static UUID id(String s) {
        UUID id = Params.uuidOrNull(s);
        if (id == null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
        return id;
    }

    private static int no(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
    }
}
