package ai.spendguard.platform.internal;

import ai.spendguard.platform.TenantLifecycleService;
import ai.spendguard.platform.TenantView;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.PageResponse;
import ai.spendguard.shared.web.Params;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Tenant read and lifecycle endpoints (10 section 3.2). Creation lives in identity (it also issues the initial admin invitation). */
@RestController
@RequestMapping("/api/v1/platform/tenants")
class PlatformTenantController {

    record RenameRequest(@NotBlank @Size(max = 200) String displayName, @NotBlank String expectedVersion) {}

    record SuspendRequest(@NotBlank @Size(max = 500) String reason, @NotBlank String expectedVersion) {}

    record ActivateRequest(@NotBlank String expectedVersion) {}

    private final TenantLifecycleService tenants;
    private final Authorizer authz;

    PlatformTenantController(TenantLifecycleService tenants, Authorizer authz) {
        this.tenants = tenants;
        this.authz = authz;
    }

    @GetMapping
    PageResponse<TenantView> list(HttpServletRequest req, @RequestParam(required = false) String status,
                                  @RequestParam(required = false) String q, @RequestParam(required = false) Integer page,
                                  @RequestParam(required = false) Integer size, @RequestParam(required = false) String sort) {
        Params.allowOnly(req, "status", "q", "page", "size", "sort");
        authz.requirePlatform(Permission.TENANT_LIFECYCLE_MANAGE);
        return tenants.list(status, q, page, size, sort);
    }

    @GetMapping("/{tenantId}")
    TenantView get(@PathVariable String tenantId) {
        authz.requirePlatform(Permission.TENANT_LIFECYCLE_MANAGE);
        return tenants.get(id(tenantId)).orElseThrow(PlatformTenantController::notFound);
    }

    @PatchMapping("/{tenantId}")
    TenantView rename(@PathVariable String tenantId, @Valid @RequestBody RenameRequest body) {
        CurrentUser u = authz.requirePlatform(Permission.TENANT_LIFECYCLE_MANAGE);
        return tenants.rename(u.id(), id(tenantId), body.displayName(), body.expectedVersion());
    }

    @PostMapping("/{tenantId}/suspend")
    TenantView suspend(@PathVariable String tenantId, @Valid @RequestBody SuspendRequest body) {
        CurrentUser u = authz.requirePlatform(Permission.TENANT_LIFECYCLE_MANAGE);
        return tenants.suspend(u.id(), id(tenantId), body.reason(), body.expectedVersion());
    }

    @PostMapping("/{tenantId}/activate")
    TenantView activate(@PathVariable String tenantId, @Valid @RequestBody ActivateRequest body) {
        CurrentUser u = authz.requirePlatform(Permission.TENANT_LIFECYCLE_MANAGE);
        return tenants.reactivate(u.id(), id(tenantId), body.expectedVersion());
    }

    private static UUID id(String s) {
        UUID id = Params.uuidOrNull(s);
        if (id == null) {
            throw notFound();
        }
        return id;
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }
}
