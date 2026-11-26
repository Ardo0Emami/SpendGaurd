package ai.spendguard.explanation.service;

import ai.spendguard.explanation.core.FactRenderer;
import ai.spendguard.explanation.service.ExplanationRepository.Row;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Explanations and the deterministic evidence summary (10 section 3.8). Tenant and user always come from the TenantContext. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
class ExplanationController {

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record ExplanationDto(String id, String expenseId, int revisionNo, String status, boolean current, boolean stale, String staleReason,
                          List<String> reasons, boolean aiGenerated, String label, String evidenceSnapshotHash, String promptVersion,
                          String templateVersion, String provider, String modelId, String createdAt, String summary,
                          List<ExplanationService.FindingView> findings, List<ExplanationService.CheckView> recommendedChecks,
                          List<ExplanationService.LimitationView> limitations, JsonNode validationReport, JsonNode rawOutput,
                          String deterministicSummaryUrl) {}

    record SummaryDto(List<FactRenderer.SummaryItem> items) {}

    record ListDto(List<ExplanationDto> items) {}

    private final ExplanationService service;
    private final Authorizer authz;

    ExplanationController(ExplanationService service, Authorizer authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping("/expenses/{expenseId}/revisions/{revisionNo}/evidence-summary")
    SummaryDto evidenceSummary(@PathVariable String expenseId, @PathVariable int revisionNo) {
        return new SummaryDto(service.evidenceSummary(id(expenseId), revisionNo));
    }

    /** 201 for a new row, 200 for a cache hit (or a request collapsed onto an identical in-flight one). */
    @PostMapping("/expenses/{expenseId}/revisions/{revisionNo}/explanations")
    ResponseEntity<ExplanationDto> request(@PathVariable String expenseId, @PathVariable int revisionNo,
                                           @RequestBody(required = false) Map<String, Object> body) {
        if (body != null && !body.isEmpty()) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "The request body must be empty.");
        }
        ExplanationService.Outcome o = service.request(id(expenseId), revisionNo);
        return ResponseEntity.status(o.created() ? HttpStatus.CREATED : HttpStatus.OK).body(dto(o.row(), new HashMap<>()));
    }

    @GetMapping("/expenses/{expenseId}/revisions/{revisionNo}/explanations")
    ListDto list(@PathVariable String expenseId, @PathVariable int revisionNo) {
        Map<Integer, String> cache = new HashMap<>();
        return new ListDto(service.list(id(expenseId), revisionNo).stream().map(r -> dto(r, cache)).toList());
    }

    @GetMapping("/expenses/{expenseId}/revisions/{revisionNo}/explanations/current")
    ExplanationDto current(@PathVariable String expenseId, @PathVariable int revisionNo) {
        return dto(service.current(id(expenseId), revisionNo), new HashMap<>());
    }

    @GetMapping("/explanations/{explanationId}")
    ExplanationDto get(@PathVariable String explanationId) {
        return dto(service.get(id(explanationId)), new HashMap<>());
    }

    private static UUID id(String s) {
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
    }

    private ExplanationDto dto(Row r, Map<Integer, String> cache) {
        TenantContext ctx = TenantContext.current();
        ExplanationService.Derived d = service.derive(r, cache);
        boolean generated = "GENERATED".equals(r.status());
        boolean raw = authz.has(Permission.EXPLANATION_RAW_READ);
        String label = "fake".equals(r.provider()) ? "Test provider (template output)" : "AI-generated, advisory";
        String summary = generated ? ExplanationService.parse(r.outputJson()).get("summary").asText() : null;
        return new ExplanationDto(r.id().toString(), r.expenseId().toString(), r.revisionNo(), r.status(), d.current(), d.stale(), d.staleReason(),
                ExplanationService.reasonsOf(r), true, label, "sha256:" + r.snapshotHash(), r.promptVersion(), r.templateVersion(), r.provider(),
                r.modelId(), Wire.ts(r.createdAt()), summary, generated ? service.findings(r) : null,
                generated ? service.checks(r) : null, generated ? service.limitations(r) : null,
                ExplanationService.parse(r.validationReportJson()), raw ? ExplanationService.parse(r.outputJson()) : null,
                "/api/v1/tenants/" + ctx.tenantId() + "/expenses/" + r.expenseId() + "/revisions/" + r.revisionNo() + "/evidence-summary");
    }
}
