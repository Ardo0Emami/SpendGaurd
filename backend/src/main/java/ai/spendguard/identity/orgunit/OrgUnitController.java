package ai.spendguard.identity.orgunit;

import ai.spendguard.identity.orgunit.OrgUnitService.OrgUnit;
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
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Org units and employee grades of the caller's own tenant (10 section 3.3). */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
class OrgUnitController {

    record CreateRequest(@NotBlank @Size(max = 150) String name, @Size(max = 64) String parentId) {}

    record UpdateRequest(@NotBlank @Size(max = 150) String name, @Size(max = 64) String parentId, @NotBlank String expectedVersion) {}

    record GradesRequest(@NotNull List<String> codes, @NotBlank String expectedVersion) {}

    private final OrgUnitService service;
    private final Authorizer authz;

    OrgUnitController(OrgUnitService service, Authorizer authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping("/org-units")
    Object list(HttpServletRequest req, @PathVariable String tenantId, @RequestParam(required = false) String parentId,
                @RequestParam(required = false) Boolean tree, @RequestParam(required = false) Integer page,
                @RequestParam(required = false) Integer size) {
        Params.allowOnly(req, "parentId", "tree", "page", "size");
        TenantContext ctx = authz.require(Permission.ORGUNIT_VIEW);
        if (Boolean.TRUE.equals(tree)) {
            return Map.of("items", service.tree(ctx.tenantId()));
        }
        return service.list(ctx.tenantId(), Params.uuidOrNull(parentId), parentId != null, page, size);
    }

    @PostMapping("/org-units")
    ResponseEntity<OrgUnit> create(@PathVariable String tenantId, @Valid @RequestBody CreateRequest body) {
        TenantContext ctx = authz.require(Permission.ORGUNIT_MANAGE);
        OrgUnit u = service.create(ctx.tenantId(), ctx.userId(), body.name(), parent(body.parentId()));
        return ResponseEntity.created(URI.create("/api/v1/tenants/" + ctx.tenantId() + "/org-units/" + u.id())).body(u);
    }

    @GetMapping("/org-units/{orgUnitId}")
    OrgUnit get(@PathVariable String tenantId, @PathVariable String orgUnitId) {
        TenantContext ctx = authz.require(Permission.ORGUNIT_VIEW);
        return service.get(ctx.tenantId(), id(orgUnitId));
    }

    @PutMapping("/org-units/{orgUnitId}")
    OrgUnit update(@PathVariable String tenantId, @PathVariable String orgUnitId, @Valid @RequestBody UpdateRequest body) {
        TenantContext ctx = authz.require(Permission.ORGUNIT_MANAGE);
        return service.update(ctx.tenantId(), ctx.userId(), id(orgUnitId), body.name(), parent(body.parentId()), body.expectedVersion());
    }

    @DeleteMapping("/org-units/{orgUnitId}")
    ResponseEntity<Void> delete(@PathVariable String tenantId, @PathVariable String orgUnitId) {
        TenantContext ctx = authz.require(Permission.ORGUNIT_MANAGE);
        service.delete(ctx.tenantId(), ctx.userId(), id(orgUnitId));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/employee-roles")
    Map<String, Object> grades(@PathVariable String tenantId) {
        TenantContext ctx = authz.require(Permission.CATEGORY_VIEW);
        return service.employeeRoles(ctx.tenantId());
    }

    @PutMapping("/employee-roles")
    Map<String, Object> replaceGrades(@PathVariable String tenantId, @Valid @RequestBody GradesRequest body) {
        TenantContext ctx = authz.require(Permission.ORGUNIT_MANAGE);
        return service.replaceEmployeeRoles(ctx.tenantId(), ctx.userId(), body.codes(), body.expectedVersion());
    }

    /** A malformed parent id is answered exactly like an unknown one (UNKNOWN_REFERENCE), never a 400. */
    private static UUID parent(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        UUID id = Params.uuidOrNull(s);
        return id != null ? id : new UUID(0, 0);
    }

    private static UUID id(String s) {
        UUID id = Params.uuidOrNull(s);
        if (id == null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
        return id;
    }
}
