package ai.spendguard.identity.member;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditEntry.Outcome;
import ai.spendguard.audit.AuditService;
import ai.spendguard.identity.persistence.MembershipRepository;
import ai.spendguard.identity.persistence.MembershipRepository.MembershipRow;
import ai.spendguard.shared.db.Applock;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * TENANT_ADMIN operations on memberships (05 section 7): unit/grade edits, role replacement, deactivation and reactivation, all
 * optimistic-locked and audited in the same transaction. The last-admin rule runs under a per-tenant applock plus a locking
 * read of the admin set, so two admins cannot remove each other concurrently under RCSI.
 */
@Service
public class MembershipAdminService {

    private final MembershipRepository memberships;
    private final InvitationService invitations;
    private final AuditService audit;
    private final Clock clock;
    private final JdbcClient jdbc;

    public MembershipAdminService(MembershipRepository memberships, InvitationService invitations, AuditService audit, Clock clock,
                                  JdbcClient jdbc) {
        this.memberships = memberships;
        this.invitations = invitations;
        this.audit = audit;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    /** Unit, grade and (INVITED only) display name. {@code orgUnitGiven} distinguishes "clear" (null) from "not provided". */
    @Transactional
    public MembershipRow patch(UUID tenantId, UUID actor, UUID membershipId, String expectedVersion, boolean orgUnitGiven, UUID orgUnitId,
                               String employeeRole, String displayName) {
        LocalDateTime now = Wire.utc(clock);
        long version = parseVersion(expectedVersion);
        MembershipRow m = memberships.findForUpdate(tenantId, membershipId, now).orElseThrow(MembershipAdminService::notFound);
        checkVersion(m, version);
        if (displayName != null && !"INVITED".equals(m.status())) {
            // global identity is not editable by a tenant admin (05 section 7)
            throw new ApiException(ErrorCode.ACCESS_DENIED, "The display name of an account cannot be changed by a tenant administrator.");
        }
        List<FieldError> errors = new ArrayList<>();
        if (orgUnitGiven && orgUnitId != null && !memberships.orgUnitActive(tenantId, orgUnitId)) {
            errors.add(new FieldError("orgUnitId", "UNKNOWN_REFERENCE", "Unknown organisation unit."));
        }
        if (employeeRole != null && !memberships.employeeRoleActive(tenantId, employeeRole)) {
            errors.add(new FieldError("employeeRole", "UNKNOWN_REFERENCE", "Unknown employee role."));
        }
        if (displayName != null && (displayName.isBlank() || displayName.length() > 200)) {
            errors.add(new FieldError("displayName", "INVALID_FORMAT", "Display name must be 1-200 characters."));
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        List<String> sets = new ArrayList<>();
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        if (orgUnitGiven) {
            sets.add("org_unit_id = :ou");
            params.put("ou", orgUnitId);
            before.put("orgUnitId", m.orgUnitId() == null ? null : m.orgUnitId().toString());
            after.put("orgUnitId", orgUnitId == null ? null : orgUnitId.toString());
        }
        if (employeeRole != null) {
            sets.add("employee_role_code = :grade");
            params.put("grade", employeeRole);
            before.put("employeeRole", m.employeeRole());
            after.put("employeeRole", employeeRole);
        }
        if (displayName != null) {
            jdbc.sql("UPDATE membership_invitation SET display_name = :n WHERE tenant_id = :t AND membership_id = :m")
                    .param("n", displayName.trim()).param("t", tenantId).param("m", membershipId).update();
        }
        if (sets.isEmpty()) {
            sets.add("status = status");
        }
        if (!memberships.update(tenantId, membershipId, version, String.join(", ", sets), params, now)) {
            throw stale(tenantId, membershipId, now);
        }
        audit.record(AuditEntry.user(tenantId, actor, "MEMBERSHIP", membershipId, "MEMBERSHIP_UPDATED").before(before).after(after));
        return memberships.find(tenantId, membershipId, now).orElseThrow();
    }

    /** PUT roles: full replacement within the closed enum. */
    @Transactional
    public MembershipRow setRoles(UUID tenantId, UUID actor, UUID membershipId, List<String> requested, String expectedVersion) {
        LocalDateTime now = Wire.utc(clock);
        long version = parseVersion(expectedVersion);
        Set<AppRole> target = parseRoles(requested);
        lockAdmins(tenantId);
        MembershipRow m = memberships.findForUpdate(tenantId, membershipId, now).orElseThrow(MembershipAdminService::notFound);
        checkVersion(m, version);
        if ("DEACTIVATED".equals(m.status())) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "A deactivated membership cannot be changed.");
        }
        Set<String> current = new HashSet<>(m.roles());
        Set<String> wanted = new HashSet<>();
        target.forEach(r -> wanted.add(r.name()));
        if (current.contains("TENANT_ADMIN") && !wanted.contains("TENANT_ADMIN") && "ACTIVE".equals(m.status())) {
            assertNotLastAdmin(tenantId, actor, m, "ROLE_REVOKED");
        }
        List<String> granted = wanted.stream().filter(r -> !current.contains(r)).sorted().toList();
        List<String> revoked = current.stream().filter(r -> !wanted.contains(r)).sorted().toList();
        granted.forEach(r -> memberships.addRole(tenantId, membershipId, r, now, actor));
        revoked.forEach(r -> memberships.removeRole(tenantId, membershipId, r));
        if (!memberships.update(tenantId, membershipId, version, "status = status", Map.of(), now)) {
            throw stale(tenantId, membershipId, now);
        }
        List<String> beforeRoles = current.stream().sorted().toList();
        List<String> afterRoles = wanted.stream().sorted().toList();
        if (!granted.isEmpty()) {
            audit.record(AuditEntry.user(tenantId, actor, "MEMBERSHIP", membershipId, "ROLE_GRANTED")
                    .before(Map.of("roles", beforeRoles)).after(Map.of("roles", afterRoles)));
        }
        if (!revoked.isEmpty()) {
            audit.record(AuditEntry.user(tenantId, actor, "MEMBERSHIP", membershipId, "ROLE_REVOKED")
                    .before(Map.of("roles", beforeRoles)).after(Map.of("roles", afterRoles)));
        }
        return memberships.find(tenantId, membershipId, now).orElseThrow();
    }

    @Transactional
    public MembershipRow deactivate(UUID tenantId, UUID actor, UUID membershipId, String reason, String expectedVersion) {
        LocalDateTime now = Wire.utc(clock);
        long version = parseVersion(expectedVersion);
        lockAdmins(tenantId);
        MembershipRow m = memberships.findForUpdate(tenantId, membershipId, now).orElseThrow(MembershipAdminService::notFound);
        checkVersion(m, version);
        if ("DEACTIVATED".equals(m.status())) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "The membership is already deactivated.");
        }
        if ("INVITED".equals(m.status())) {
            // an invited membership has no account yet (CK_membership_user), so it stays INVITED without a valid token
            invitations.revokeForDeactivation(tenantId, actor, membershipId, now);
            memberships.update(tenantId, membershipId, version, "status = status", Map.of(), now);
            return memberships.find(tenantId, membershipId, now).orElseThrow();
        }
        if (m.roles().contains("TENANT_ADMIN")) {
            assertNotLastAdmin(tenantId, actor, m, "MEMBERSHIP_DEACTIVATED");
        }
        if (!memberships.update(tenantId, membershipId, version, "status = 'DEACTIVATED', deactivated_at = :now", Map.of(), now)) {
            throw stale(tenantId, membershipId, now);
        }
        audit.record(AuditEntry.user(tenantId, actor, "MEMBERSHIP", membershipId, "MEMBERSHIP_DEACTIVATED")
                .before(Map.of("status", "ACTIVE")).after(Map.of("status", "DEACTIVATED"))
                .details(reason == null || reason.isBlank() ? null : Map.of("reason", reason)));
        return memberships.find(tenantId, membershipId, now).orElseThrow();
    }

    @Transactional
    public MembershipRow reactivate(UUID tenantId, UUID actor, UUID membershipId, String expectedVersion) {
        LocalDateTime now = Wire.utc(clock);
        long version = parseVersion(expectedVersion);
        MembershipRow m = memberships.findForUpdate(tenantId, membershipId, now).orElseThrow(MembershipAdminService::notFound);
        checkVersion(m, version);
        if (!"DEACTIVATED".equals(m.status())) {
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "Only a deactivated membership can be reactivated.");
        }
        if (!memberships.update(tenantId, membershipId, version, "status = 'ACTIVE', deactivated_at = NULL", Map.of(), now)) {
            throw stale(tenantId, membershipId, now);
        }
        audit.record(AuditEntry.user(tenantId, actor, "MEMBERSHIP", membershipId, "MEMBERSHIP_REACTIVATED")
                .before(Map.of("status", "DEACTIVATED")).after(Map.of("status", "ACTIVE")));
        return memberships.find(tenantId, membershipId, now).orElseThrow();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private void lockAdmins(UUID tenantId) {
        if (!Applock.tryExclusive(jdbc, "spendguard:tenant-admins:" + tenantId, 10_000)) {
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "The service is busy; retry shortly.").retryAfter(1);
        }
    }

    /** 409 LAST_TENANT_ADMIN, audited as an independent CONFLICT event (the transaction rolls back). */
    private void assertNotLastAdmin(UUID tenantId, UUID actor, MembershipRow m, String action) {
        if (memberships.otherActiveAdmins(tenantId, m.id()) == 0) {
            audit.recordIndependent(AuditEntry.user(tenantId, actor, "MEMBERSHIP", m.id(), action).outcome(Outcome.CONFLICT)
                    .details(Map.of("reason", "LAST_TENANT_ADMIN")));
            throw new ApiException(ErrorCode.LAST_TENANT_ADMIN, "The last tenant administrator cannot be removed or deactivated.");
        }
    }

    static Set<AppRole> parseRoles(List<String> requested) {
        List<FieldError> errors = new ArrayList<>();
        Set<AppRole> out = EnumSet.noneOf(AppRole.class);
        if (requested == null || requested.isEmpty()) {
            errors.add(new FieldError("roles", "REQUIRED", "At least one role is required."));
        } else {
            for (String r : requested) {
                try {
                    out.add(AppRole.valueOf(r));
                } catch (IllegalArgumentException | NullPointerException e) {
                    errors.add(new FieldError("roles", "INVALID_ENUM", "Unknown role."));
                }
            }
        }
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
        return out;
    }

    static long parseVersion(String v) {
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException | NullPointerException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("expectedVersion", "INVALID_FORMAT", "Invalid version.")), Map.of());
        }
    }

    static void checkVersion(MembershipRow m, long expected) {
        if (m.version() != expected) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The membership was modified by someone else.", List.of(),
                    Map.of("currentVersion", Long.toString(m.version())));
        }
    }

    private ApiException stale(UUID tenantId, UUID membershipId, LocalDateTime now) {
        String cur = memberships.find(tenantId, membershipId, now).map(r -> Long.toString(r.version())).orElse("0");
        return new ApiException(ErrorCode.STALE_VERSION, "The membership was modified by someone else.", List.of(), Map.of("currentVersion", cur));
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }
}
