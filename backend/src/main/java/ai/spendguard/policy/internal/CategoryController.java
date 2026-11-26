package ai.spendguard.policy.internal;

import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.Params;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/categories")
class CategoryController {

    record CreateRequest(@NotBlank String code, @NotBlank String displayName) {}

    record UpdateRequest(@NotBlank String displayName, @NotNull Boolean active, @NotBlank String expectedVersion) {}

    private final CategoryService service;
    private final Authorizer authz;

    CategoryController(CategoryService service, Authorizer authz) {
        this.service = service;
        this.authz = authz;
    }

    @GetMapping
    Map<String, Object> list(HttpServletRequest req, @PathVariable String tenantId, @RequestParam(required = false) Boolean active) {
        Params.allowOnly(req, "active");
        TenantContext ctx = authz.require(Permission.CATEGORY_VIEW);
        return Map.of("items", service.list(ctx.tenantId(), active));
    }

    @PostMapping
    ResponseEntity<Map<String, Object>> create(@PathVariable String tenantId, @Valid @RequestBody CreateRequest body) {
        TenantContext ctx = authz.require(Permission.CATEGORY_MANAGE);
        Map<String, Object> c = service.create(ctx.tenantId(), ctx.userId(), body.code(), body.displayName());
        return ResponseEntity.created(URI.create("/api/v1/tenants/" + ctx.tenantId() + "/categories/" + c.get("id"))).body(c);
    }

    @PutMapping("/{categoryId}")
    Map<String, Object> update(@PathVariable String tenantId, @PathVariable String categoryId, @Valid @RequestBody UpdateRequest body) {
        TenantContext ctx = authz.require(Permission.CATEGORY_MANAGE);
        return service.update(ctx.tenantId(), ctx.userId(), categoryId, body.displayName(), body.active(), body.expectedVersion());
    }
}
