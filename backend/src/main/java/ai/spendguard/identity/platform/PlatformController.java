package ai.spendguard.identity.platform;

import ai.spendguard.identity.persistence.UserRepository.UserRow;
import ai.spendguard.platform.ProvisionTenantCommand;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.Params;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform endpoints that need account operations (10 section 3.2): tenant creation (issues the initial admin invitation),
 * platform admins and credential reset. Tenant reads and lifecycle live in the platform module.
 */
@RestController
@RequestMapping("/api/v1/platform")
class PlatformController {

    record InitialAdmin(@NotBlank @Size(max = 320) String email, @NotBlank @Size(max = 200) String displayName) {}

    record CreateTenantRequest(@NotBlank @Size(max = 63) String slug, @NotBlank @Size(max = 200) String displayName,
                               @NotBlank @Size(max = 3) String defaultCurrency, @NotBlank @Size(max = 64) String timeZone,
                               @NotNull @Valid InitialAdmin initialAdmin) {}

    record CreateAdminRequest(@NotBlank @Size(max = 320) String email, @NotBlank @Size(max = 200) String displayName) {}

    private final PlatformAdminService service;
    private final Authorizer authz;

    PlatformController(PlatformAdminService service, Authorizer authz) {
        this.service = service;
        this.authz = authz;
    }

    @PostMapping("/tenants")
    ResponseEntity<Map<String, Object>> createTenant(@Valid @RequestBody CreateTenantRequest body) {
        CurrentUser u = authz.requirePlatform(Permission.TENANT_LIFECYCLE_MANAGE);
        var p = service.provisionTenant(u.id(), new ProvisionTenantCommand(body.slug(), body.displayName(), body.defaultCurrency(),
                body.timeZone()), body.initialAdmin().email(), body.initialAdmin().displayName());
        Map<String, Object> out = new LinkedHashMap<>();
        var t = p.tenant();
        out.put("id", t.id());
        out.put("slug", t.slug());
        out.put("displayName", t.displayName());
        out.put("status", t.status());
        out.put("defaultCurrency", t.defaultCurrency());
        out.put("timeZone", t.timeZone());
        out.put("version", t.version());
        out.put("createdAt", t.createdAt());
        out.put("suspendedAt", t.suspendedAt());
        out.put("initialAdmin", Map.of("membershipId", p.initialAdmin().membershipId(), "invitation",
                Map.of("token", p.initialAdmin().token(), "expiresAt", Wire.ts(p.initialAdmin().expiresAt()))));
        return ResponseEntity.created(URI.create("/api/v1/platform/tenants/" + t.id())).header(HttpHeaders.CACHE_CONTROL, "no-store").body(out);
    }

    @GetMapping("/admins")
    Map<String, Object> admins() {
        authz.requirePlatform(Permission.PLATFORM_ADMIN_MANAGE);
        return Map.of("items", service.admins().stream().map(PlatformController::admin).toList());
    }

    @PostMapping("/admins")
    ResponseEntity<Map<String, Object>> createAdmin(@Valid @RequestBody CreateAdminRequest body) {
        CurrentUser u = authz.requirePlatform(Permission.PLATFORM_ADMIN_MANAGE);
        var created = service.createAdmin(u.id(), body.email(), body.displayName());
        Map<String, Object> out = admin(created.getKey());
        out.put("credentialSetup", Map.of("token", created.getValue().token(), "expiresAt", Wire.ts(created.getValue().expiresAt())));
        return ResponseEntity.created(URI.create("/api/v1/platform/admins/" + created.getKey().id())).header(HttpHeaders.CACHE_CONTROL, "no-store").body(out);
    }

    @DeleteMapping("/admins/{userId}")
    ResponseEntity<Void> deleteAdmin(@PathVariable String userId) {
        CurrentUser u = authz.requirePlatform(Permission.PLATFORM_ADMIN_MANAGE);
        service.removeAdmin(u.id(), id(userId));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/users/{userId}/credential-reset")
    ResponseEntity<Map<String, Object>> credentialReset(@PathVariable String userId) {
        CurrentUser u = authz.requirePlatform(Permission.PLATFORM_ADMIN_MANAGE);
        var token = service.credentialReset(u.id(), id(userId));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("token", token.token(), "expiresAt", Wire.ts(token.expiresAt())));
    }

    private static Map<String, Object> admin(UserRow u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("userId", u.id());
        m.put("email", u.email());
        m.put("displayName", u.displayName());
        return m;
    }

    private static UUID id(String s) {
        UUID id = Params.uuidOrNull(s);
        if (id == null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
        return id;
    }
}
