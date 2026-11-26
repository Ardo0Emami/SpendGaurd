package ai.spendguard.identity.member;

import ai.spendguard.identity.persistence.MembershipRepository;
import ai.spendguard.identity.persistence.MembershipRepository.MembershipRow;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.PageResponse;
import ai.spendguard.shared.web.Params;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Memberships and invitations of the caller's own tenant (10 section 3.3). The tenant always comes from the TenantContext. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
class MembershipController {

    record InviteRequest(@NotBlank @Size(max = 320) String email, @NotBlank @Size(max = 200) String displayName,
                         @Size(max = 64) String orgUnitId, @Size(max = 32) String employeeRole, @NotNull List<String> roles) {}

    record VersionRequest(@NotBlank String expectedVersion) {}

    record RolesRequest(@NotNull List<String> roles, @NotBlank String expectedVersion) {}

    record DeactivateRequest(@Size(max = 500) String reason, @NotBlank String expectedVersion) {}

    private static final Set<String> PATCH_FIELDS = Set.of("orgUnitId", "employeeRole", "displayName", "expectedVersion");

    private final MembershipRepository memberships;
    private final MembershipAdminService admin;
    private final InvitationService invitations;
    private final Authorizer authz;
    private final Clock clock;

    MembershipController(MembershipRepository memberships, MembershipAdminService admin, InvitationService invitations, Authorizer authz,
                         Clock clock) {
        this.memberships = memberships;
        this.admin = admin;
        this.invitations = invitations;
        this.authz = authz;
        this.clock = clock;
    }

    @GetMapping("/memberships")
    PageResponse<Map<String, Object>> list(HttpServletRequest req, @PathVariable String tenantId, @RequestParam(required = false) String status,
                                          @RequestParam(required = false) String role, @RequestParam(required = false) String orgUnitId,
                                          @RequestParam(required = false) String q, @RequestParam(required = false) Integer page,
                                          @RequestParam(required = false) Integer size, @RequestParam(required = false) String sort) {
        Params.allowOnly(req, "status", "role", "orgUnitId", "q", "page", "size", "sort");
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_VIEW);
        boolean full = fullView(ctx);
        List<String> statuses = full ? Params.csv(status) : List.of("ACTIVE"); // the directory lists active people only
        PageResponse<MembershipRow> p = memberships.list(ctx.tenantId(), statuses, role, Params.uuidOrNull(orgUnitId), orgUnitId != null, q,
                page, size, sort, Wire.utc(clock));
        return new PageResponse<>(p.items().stream().map(r -> view(r, full)).toList(), p.page(), p.size(), p.totalItems(), p.totalPages());
    }

    @GetMapping("/memberships/{membershipId}")
    Map<String, Object> get(@PathVariable String tenantId, @PathVariable String membershipId) {
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_VIEW);
        boolean full = fullView(ctx);
        MembershipRow r = memberships.find(ctx.tenantId(), id(membershipId), Wire.utc(clock)).orElseThrow(MembershipAdminService::notFound);
        if (!full && !"ACTIVE".equals(r.status())) {
            throw MembershipAdminService.notFound();
        }
        return view(r, full);
    }

    @PostMapping("/invitations")
    ResponseEntity<Map<String, Object>> invite(@PathVariable String tenantId, @Valid @RequestBody InviteRequest body) {
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_MANAGE);
        List<AppRole> roles = List.copyOf(MembershipAdminService.parseRoles(body.roles()));
        authz.assertCanGrant(ctx, roles);
        UUID orgUnit = Params.uuidOrNull(body.orgUnitId());
        if (body.orgUnitId() != null && orgUnit == null) {
            orgUnit = new UUID(0, 0); // malformed id: answered exactly like an unknown one
        }
        InvitationService.Issued issued = invitations.issue(ctx.tenantId(), ctx.userId(), body.email(), body.displayName(), orgUnit,
                body.employeeRole(), roles);
        return ResponseEntity.created(URI.create("/api/v1/tenants/" + ctx.tenantId() + "/memberships/" + issued.membershipId()))
                .body(invitation(issued));
    }

    @PostMapping("/invitations/{membershipId}/reissue")
    ResponseEntity<Map<String, Object>> reissue(@PathVariable String tenantId, @PathVariable String membershipId,
                                                @Valid @RequestBody VersionRequest body) {
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_MANAGE);
        InvitationService.Issued issued = invitations.reissue(ctx.tenantId(), ctx.userId(), id(membershipId), body.expectedVersion());
        return ResponseEntity.created(URI.create("/api/v1/tenants/" + ctx.tenantId() + "/memberships/" + issued.membershipId()))
                .body(invitation(issued));
    }

    @PostMapping("/invitations/{membershipId}/revoke")
    ResponseEntity<Void> revoke(@PathVariable String tenantId, @PathVariable String membershipId, @Valid @RequestBody VersionRequest body) {
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_MANAGE);
        invitations.revoke(ctx.tenantId(), ctx.userId(), id(membershipId), body.expectedVersion());
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/memberships/{membershipId}")
    Map<String, Object> patch(@PathVariable String tenantId, @PathVariable String membershipId, @RequestBody JsonNode body) {
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_MANAGE);
        body.fieldNames().forEachRemaining(f -> {
            if (!PATCH_FIELDS.contains(f)) {
                throw new ApiException(ErrorCode.MALFORMED_REQUEST, "Unknown field: " + f.replaceAll("[^A-Za-z0-9_]", "_"));
            }
        });
        if (!body.hasNonNull("expectedVersion") || !body.get("expectedVersion").isTextual()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new ApiException.FieldError("expectedVersion", "REQUIRED", "expectedVersion is required.")), Map.of());
        }
        boolean ouGiven = body.has("orgUnitId");
        UUID ou = null;
        if (ouGiven && !body.get("orgUnitId").isNull()) {
            ou = Params.uuidOrNull(body.get("orgUnitId").asText());
            if (ou == null) {
                ou = new UUID(0, 0);
            }
        }
        MembershipRow r = admin.patch(ctx.tenantId(), ctx.userId(), id(membershipId), body.get("expectedVersion").asText(), ouGiven, ou,
                text(body, "employeeRole"), text(body, "displayName"));
        return view(r, true);
    }

    @PutMapping("/memberships/{membershipId}/roles")
    Map<String, Object> roles(@PathVariable String tenantId, @PathVariable String membershipId, @Valid @RequestBody RolesRequest body) {
        TenantContext ctx = authz.require(Permission.ROLE_ASSIGN);
        authz.assertCanGrant(ctx, MembershipAdminService.parseRoles(body.roles()));
        return view(admin.setRoles(ctx.tenantId(), ctx.userId(), id(membershipId), body.roles(), body.expectedVersion()), true);
    }

    @PostMapping("/memberships/{membershipId}/deactivate")
    Map<String, Object> deactivate(@PathVariable String tenantId, @PathVariable String membershipId, @Valid @RequestBody DeactivateRequest body) {
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_MANAGE);
        return view(admin.deactivate(ctx.tenantId(), ctx.userId(), id(membershipId), body.reason(), body.expectedVersion()), true);
    }

    @PostMapping("/memberships/{membershipId}/activate")
    Map<String, Object> activate(@PathVariable String tenantId, @PathVariable String membershipId, @Valid @RequestBody VersionRequest body) {
        TenantContext ctx = authz.require(Permission.MEMBERSHIP_MANAGE);
        return view(admin.reactivate(ctx.tenantId(), ctx.userId(), id(membershipId), body.expectedVersion()), true);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** TENANT_ADMIN and AUDITOR see the full row; a REVIEWER only the name-only directory (05 section 6.3 row 8). */
    private static boolean fullView(TenantContext ctx) {
        return ctx.hasAny(AppRole.TENANT_ADMIN, AppRole.AUDITOR);
    }

    private static Map<String, Object> view(MembershipRow r, boolean full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("displayName", r.displayName());
        m.put("status", r.status());
        if (!full) {
            return m;
        }
        m.put("email", r.email());
        m.put("roles", r.roles());
        m.put("employeeRole", r.employeeRole());
        m.put("orgUnitId", r.orgUnitId());
        m.put("version", Long.toString(r.version()));
        m.put("invitationStatus", r.invitationStatus());
        m.put("invitationExpiresAt", Wire.ts(r.invitationExpiresAt()));
        m.put("createdAt", Wire.ts(r.createdAt()));
        return m;
    }

    private static Map<String, Object> invitation(InvitationService.Issued i) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("membershipId", i.membershipId());
        m.put("status", "INVITED");
        m.put("email", i.email());
        m.put("expiresAt", Wire.ts(i.expiresAt()));
        m.put("invitation", Map.of("token", i.token(), "expiresAt", Wire.ts(i.expiresAt())));
        return m;
    }

    private static String text(JsonNode body, String field) {
        return body.hasNonNull(field) ? body.get(field).asText() : null;
    }

    private static UUID id(String s) {
        UUID id = Params.uuidOrNull(s);
        if (id == null) {
            throw MembershipAdminService.notFound();
        }
        return id;
    }
}
