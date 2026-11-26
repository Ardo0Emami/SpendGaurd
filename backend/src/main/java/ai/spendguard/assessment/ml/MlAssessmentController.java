package ai.spendguard.assessment.ml;

import ai.spendguard.assessment.ml.MlCommandService.Outcome;
import ai.spendguard.assessment.ml.MlCommandService.RevisionRef;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.Params;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** ML assessment list, retry and reassessment (10 section 3.6). REVIEWER only, never on the reviewer's own expense (D11, HC1). */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/expenses/{expenseId}/revisions/{revisionNo}/assessments/ml")
class MlAssessmentController {

    record ReassessRequest(String modelVersionId) {}

    private final MlCommandService commands;
    private final Authorizer authz;

    MlAssessmentController(MlCommandService commands, Authorizer authz) {
        this.commands = commands;
        this.authz = authz;
    }

    @GetMapping
    List<? extends JsonNode> list(HttpServletRequest req, @PathVariable String expenseId, @PathVariable int revisionNo,
                                  @RequestParam(required = false, defaultValue = "false") boolean includeAttempts) {
        Params.allowOnly(req, "includeAttempts");
        TenantContext ctx = TenantContext.current();
        RevisionRef rev = commands.resolve(ctx.tenantId(), uuid(expenseId), revisionNo);
        authz.require(Permission.ASSESSMENT_READ);
        return commands.list(ctx.tenantId(), rev, includeAttempts);
    }

    @PostMapping("/{mlAssessmentId}/retry")
    ResponseEntity<JsonNode> retry(@PathVariable String expenseId, @PathVariable int revisionNo, @PathVariable String mlAssessmentId,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        TenantContext ctx = TenantContext.current();
        RevisionRef rev = commands.resolve(ctx.tenantId(), uuid(expenseId), revisionNo);
        authz.require(Permission.ASSESSMENT_RETRY);
        Authorizer.assertNotOwnExpense(ctx.userId(), rev.ownerUserId());
        return respond(commands.retry(ctx.tenantId(), ctx.userId(), rev, uuid(mlAssessmentId), key));
    }

    @PostMapping("/reassessments")
    ResponseEntity<JsonNode> reassess(@PathVariable String expenseId, @PathVariable int revisionNo,
                                      @RequestBody(required = false) ReassessRequest body,
                                      @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        TenantContext ctx = TenantContext.current();
        RevisionRef rev = commands.resolve(ctx.tenantId(), uuid(expenseId), revisionNo);
        authz.require(Permission.ASSESSMENT_RETRY);
        Authorizer.assertNotOwnExpense(ctx.userId(), rev.ownerUserId());
        UUID model = body == null || body.modelVersionId() == null ? null : uuid(body.modelVersionId());
        return respond(commands.reassess(ctx.tenantId(), ctx.userId(), rev, model, key));
    }

    private static ResponseEntity<JsonNode> respond(Outcome o) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(o.status());
        if (o.replayed()) {
            b.header("Idempotent-Replayed", "true");
        }
        return b.body(o.body());
    }

    private static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
    }
}
