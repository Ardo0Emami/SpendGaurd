package ai.spendguard.identity.auth;

import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.CurrentUser;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Self-service (any authenticated user) and the tenant's own metadata (10 sections 3.1, 3.3). */
@RestController
class MeController {

    record PasswordChange(@NotBlank @Size(max = 4096) String currentPassword, @NotBlank @Size(max = 4096) String newPassword) {}

    private final MeService me;
    private final AuthService auth;
    private final SessionAuthenticator sessions;
    private final Authorizer authz;

    MeController(MeService me, AuthService auth, SessionAuthenticator sessions, Authorizer authz) {
        this.me = me;
        this.auth = auth;
        this.sessions = sessions;
        this.authz = authz;
    }

    @GetMapping("/api/v1/me")
    MeResponse me() {
        CurrentUser u = CurrentUser.current();
        return me.me(u.id(), u.email(), u.displayName(), u.platformAdmin());
    }

    @PostMapping("/api/v1/me/password")
    ResponseEntity<Void> changePassword(@Valid @RequestBody PasswordChange body, HttpServletRequest req, HttpServletResponse res) {
        CurrentUser u = CurrentUser.current();
        auth.changePassword(u, body.currentPassword(), body.newPassword(), req.getSession().getId());
        sessions.rotateSessionId(req, res); // all other sessions were revoked; the current one gets a new id
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/tenants/{tenantId}")
    Map<String, Object> tenant(@org.springframework.web.bind.annotation.PathVariable String tenantId) {
        TenantContext ctx = authz.require(Permission.TENANT_VIEW);
        return tenantSummary(ctx);
    }

    @GetMapping("/api/v1/tenants/{tenantId}/me")
    Map<String, Object> tenantMe(@org.springframework.web.bind.annotation.PathVariable String tenantId) {
        TenantContext ctx = authz.require(Permission.TENANT_VIEW);
        List<String> roles = ctx.roles().stream().map(Enum::name).sorted().toList();
        // UI gating only: the server re-checks every request
        List<String> permissions = Arrays.stream(Permission.values()).filter(ctx::has).map(Enum::name).sorted().toList();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenant", tenantSummary(ctx));
        m.put("membership", Map.of("id", ctx.membershipId(), "membershipId", ctx.membershipId(), "roles", roles));
        m.put("roles", roles);
        m.put("permissions", permissions);
        return m;
    }

    private static Map<String, Object> tenantSummary(TenantContext ctx) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ctx.tenantId());
        m.put("slug", ctx.slug());
        m.put("displayName", ctx.displayName());
        m.put("status", "ACTIVE");
        m.put("defaultCurrency", ctx.defaultCurrency());
        m.put("timeZone", ctx.zone().getId());
        return m;
    }
}
