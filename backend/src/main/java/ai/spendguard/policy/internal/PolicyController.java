package ai.spendguard.policy.internal;

import ai.spendguard.policy.internal.PolicyService.RuleIn;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.Params;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/policies")
class PolicyController {

    record CreatePolicy(@NotBlank String name, String description) {}

    record PatchPolicy(String name, String description, @NotBlank String expectedVersion) {}

    record CreateDraft(String effectiveFrom, String copyFromVersionId) {}

    record ReplaceDraft(String effectiveFrom, List<RuleIn> rules, @NotBlank String expectedVersion) {}

    record Publish(@NotBlank String expectedVersion) {}

    private final PolicyService service;
    private final Authorizer authz;

    PolicyController(PolicyService service, Authorizer authz) {
        this.service = service;
        this.authz = authz;
    }

    private String base(TenantContext ctx) {
        return "/api/v1/tenants/" + ctx.tenantId() + "/policies/";
    }

    @GetMapping
    Object list(HttpServletRequest req, @PathVariable String tenantId, @RequestParam(required = false) Integer page,
                @RequestParam(required = false) Integer size) {
        Params.allowOnly(req, "page", "size");
        TenantContext ctx = authz.require(Permission.POLICY_VIEW);
        return service.list(ctx.tenantId(), ctx.has(Permission.POLICY_MANAGE), page, size);
    }

    @PostMapping
    ResponseEntity<Map<String, Object>> create(@PathVariable String tenantId, @Valid @RequestBody CreatePolicy body) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        Map<String, Object> p = service.create(ctx.tenantId(), ctx.userId(), body.name(), body.description());
        return ResponseEntity.created(URI.create(base(ctx) + p.get("id"))).body(p);
    }

    @GetMapping("/{policyId}")
    Map<String, Object> get(@PathVariable String tenantId, @PathVariable String policyId) {
        TenantContext ctx = authz.require(Permission.POLICY_VIEW);
        return service.get(ctx.tenantId(), id(policyId), ctx.has(Permission.POLICY_MANAGE));
    }

    @PatchMapping("/{policyId}")
    Map<String, Object> patch(@PathVariable String tenantId, @PathVariable String policyId, @Valid @RequestBody PatchPolicy body) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        return service.patch(ctx.tenantId(), ctx.userId(), id(policyId), body.name(), body.description(), body.expectedVersion());
    }

    @GetMapping("/{policyId}/versions")
    Map<String, Object> versions(HttpServletRequest req, @PathVariable String tenantId, @PathVariable String policyId,
                                 @RequestParam(required = false) String status) {
        Params.allowOnly(req, "status");
        TenantContext ctx = authz.require(Permission.POLICY_VIEW);
        return Map.of("items", service.versions(ctx.tenantId(), id(policyId), ctx.has(Permission.POLICY_MANAGE), Params.csv(status), false));
    }

    @PostMapping("/{policyId}/versions")
    ResponseEntity<Map<String, Object>> createDraft(@PathVariable String tenantId, @PathVariable String policyId,
                                                    @Valid @RequestBody CreateDraft body) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        Map<String, Object> v = service.createDraft(ctx.tenantId(), ctx.userId(), id(policyId), body.effectiveFrom(), body.copyFromVersionId());
        return ResponseEntity.created(URI.create(base(ctx) + policyId + "/versions/" + v.get("id"))).body(v);
    }

    @GetMapping("/{policyId}/versions/{versionId}")
    Map<String, Object> version(@PathVariable String tenantId, @PathVariable String policyId, @PathVariable String versionId) {
        TenantContext ctx = authz.require(Permission.POLICY_VIEW);
        return service.version(ctx.tenantId(), id(policyId), id(versionId), ctx.has(Permission.POLICY_MANAGE));
    }

    @PutMapping("/{policyId}/versions/{versionId}")
    Map<String, Object> replace(@PathVariable String tenantId, @PathVariable String policyId, @PathVariable String versionId,
                                @Valid @RequestBody ReplaceDraft body) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        return service.replaceDraft(ctx.tenantId(), ctx.userId(), id(policyId), id(versionId), body.effectiveFrom(), body.rules(), body.expectedVersion());
    }

    @DeleteMapping("/{policyId}/versions/{versionId}")
    ResponseEntity<Void> deleteDraft(@PathVariable String tenantId, @PathVariable String policyId, @PathVariable String versionId) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        service.deleteDraft(ctx.tenantId(), ctx.userId(), id(policyId), id(versionId));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{policyId}/versions/{versionId}/rules")
    ResponseEntity<Map<String, Object>> addRule(@PathVariable String tenantId, @PathVariable String policyId, @PathVariable String versionId,
                                                @RequestBody RuleIn body) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        Map<String, Object> r = service.addRule(ctx.tenantId(), ctx.userId(), id(policyId), id(versionId), body);
        return ResponseEntity.created(URI.create(base(ctx) + policyId + "/versions/" + versionId + "/rules/" + r.get("id"))).body(r);
    }

    @PutMapping("/{policyId}/versions/{versionId}/rules/{ruleId}")
    Map<String, Object> updateRule(@PathVariable String tenantId, @PathVariable String policyId, @PathVariable String versionId,
                                   @PathVariable String ruleId, @RequestBody RuleIn body) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        return service.updateRule(ctx.tenantId(), ctx.userId(), id(policyId), id(versionId), id(ruleId), body);
    }

    @DeleteMapping("/{policyId}/versions/{versionId}/rules/{ruleId}")
    ResponseEntity<Void> deleteRule(@PathVariable String tenantId, @PathVariable String policyId, @PathVariable String versionId,
                                    @PathVariable String ruleId) {
        TenantContext ctx = authz.require(Permission.POLICY_MANAGE);
        service.deleteRule(ctx.tenantId(), ctx.userId(), id(policyId), id(versionId), id(ruleId));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{policyId}/versions/{versionId}/publish")
    Map<String, Object> publish(@PathVariable String tenantId, @PathVariable String policyId, @PathVariable String versionId,
                                @Valid @RequestBody Publish body) {
        TenantContext ctx = authz.require(Permission.POLICY_PUBLISH);
        return service.publish(ctx.tenantId(), ctx.userId(), ctx.zone(), id(policyId), id(versionId), body.expectedVersion());
    }

    private static UUID id(String s) {
        UUID id = Params.uuidOrNull(s);
        if (id == null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
        return id;
    }
}
