package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Tenant isolation and authorization: SEC-TEN-01..07, 11..13, SEC-AUTHZ-02..07, 11, SEC-DB-01. */
class TenantIsolationIT extends ApiIntegrationTest {

    private static ObjectNode stripVolatile(Response r) {
        ObjectNode n = ((ObjectNode) r.json()).deepCopy();
        n.remove(List.of("instance", "correlationId", "timestamp"));
        return n;
    }

    private String orgUnit(ApiClient admin, TenantFx t, String name) {
        Response r = admin.post(fx.path(t, "/org-units"), Map.of("name", name));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return r.json("id");
    }

    @Test
    void nonMemberNonexistentAndMalformedTenantAreIndistinguishable404_SEC_TEN_01() {
        TenantFx a = fx.tenant();
        TenantFx b = fx.tenant();
        ApiClient userA = fx.login(fx.member(a, AppRole.TENANT_ADMIN));
        Response foreign = userA.get("/api/v1/tenants/" + b.id() + "/memberships");
        Response missing = userA.get("/api/v1/tenants/" + UUID.randomUUID() + "/memberships");
        Response malformed = userA.get("/api/v1/tenants/not-a-uuid/memberships");
        assertThat(foreign.status()).isEqualTo(404);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(malformed.status()).isEqualTo(404);
        assertThat(foreign.code()).isEqualTo("RESOURCE_NOT_FOUND");
        assertThat(stripVolatile(foreign)).isEqualTo(stripVolatile(missing)).isEqualTo(stripVolatile(malformed));
    }

    @Test
    void crossTenantIdManipulationIs404AcrossGetUpdateListAndSearch_SEC_TEN_02_03_04() {
        TenantFx a = fx.tenant();
        TenantFx b = fx.tenant();
        ApiClient adminA = fx.login(fx.member(a, AppRole.TENANT_ADMIN));
        UserFx adminBUser = fx.member(b, AppRole.TENANT_ADMIN);
        ApiClient adminB = fx.login(adminBUser);
        UserFx memberB = fx.member(b, AppRole.EMPLOYEE);
        String ouB = orgUnit(adminB, b, "Sales");
        String inviteB = fx.invite(adminB, b, "invited-b@example.test", "EMPLOYEE").json("membershipId");
        String versionB = fx.membershipVersion(b.id(), memberB.membershipId());

        String m = fx.path(a, "/memberships/") + memberB.membershipId();
        assertThat(adminA.get(m).status()).isEqualTo(404);
        assertThat(adminA.patch(m, Map.of("employeeRole", "MANAGER", "expectedVersion", versionB)).status()).isEqualTo(404);
        assertThat(adminA.put(m + "/roles", Map.of("roles", List.of("AUDITOR"), "expectedVersion", versionB)).status()).isEqualTo(404);
        assertThat(adminA.post(m + "/deactivate", Map.of("expectedVersion", versionB)).status()).isEqualTo(404);
        assertThat(adminA.post(m + "/activate", Map.of("expectedVersion", versionB)).status()).isEqualTo(404);
        assertThat(adminA.post(fx.path(a, "/invitations/") + inviteB + "/reissue", Map.of("expectedVersion", "0")).status()).isEqualTo(404);
        assertThat(adminA.post(fx.path(a, "/invitations/") + inviteB + "/revoke", Map.of("expectedVersion", "0")).status()).isEqualTo(404);
        assertThat(adminA.get(fx.path(a, "/org-units/") + ouB).status()).isEqualTo(404);
        assertThat(adminA.put(fx.path(a, "/org-units/") + ouB, Map.of("name", "x", "expectedVersion", "AAAAAAAAB9E=")).status()).isEqualTo(404);
        assertThat(adminA.delete(fx.path(a, "/org-units/") + ouB).status()).isEqualTo(404);
        // tenant B's data is intact
        assertThat(jdbc.sql("SELECT status FROM membership WHERE id = :id").param("id", memberB.membershipId()).query(String.class).single())
                .isEqualTo("ACTIVE");

        // lists and searches never contain foreign rows; foreign ids as filters give empty results
        Response list = adminA.get(fx.path(a, "/memberships"));
        assertThat(list.node("items")).hasSize(1);
        assertThat(adminA.get(fx.path(a, "/memberships?orgUnitId=" + ouB)).node("items")).isEmpty();
        assertThat(adminA.get(fx.path(a, "/memberships?q=invited-b")).node("items")).isEmpty();
        assertThat(adminA.get(fx.path(a, "/memberships?q=" + memberB.email().substring(0, 8))).node("items")).isEmpty();
        assertThat(adminA.get(fx.path(a, "/org-units?tree=true")).node("items")).isEmpty();
        assertThat(adminA.get(fx.path(a, "/org-units?parentId=" + ouB)).node("items")).isEmpty();
        Response audit = adminA.get(fx.path(a, "/audit-events?limit=200"));
        assertThat(audit.status()).isEqualTo(200);
        audit.node("items").forEach(e -> assertThat(e.get("tenantId").asText()).isEqualTo(a.id().toString()));
        assertThat(adminA.get(fx.path(a, "/audit-events?resourceId=" + ouB)).node("items")).isEmpty();
        assertThat(adminA.get(fx.path(a, "/audit-events?resourceId=" + memberB.membershipId())).node("items")).isEmpty();
    }

    @Test
    void foreignOrBodyTenantIdsAreRejected_SEC_TEN_06_07_AUTHZ_07() {
        TenantFx a = fx.tenant();
        TenantFx b = fx.tenant();
        ApiClient adminA = fx.login(fx.member(a, AppRole.TENANT_ADMIN));
        ApiClient adminB = fx.login(fx.member(b, AppRole.TENANT_ADMIN));
        String ouB = orgUnit(adminB, b, "Finance");
        Map<String, Object> base = Map.of("email", "x1@example.test", "displayName", "X", "roles", List.of("EMPLOYEE"));

        Response withTenant = adminA.post(fx.path(a, "/invitations"), Map.of("email", "x1@example.test", "displayName", "X",
                "roles", List.of("EMPLOYEE"), "tenantId", b.id().toString()));
        assertThat(withTenant.status()).isEqualTo(400);
        assertThat(withTenant.code()).isEqualTo("MALFORMED_REQUEST");

        Response foreignOu = adminA.post(fx.path(a, "/invitations"), Map.of("email", "x2@example.test", "displayName", "X",
                "roles", List.of("EMPLOYEE"), "orgUnitId", ouB));
        Response missingOu = adminA.post(fx.path(a, "/invitations"), Map.of("email", "x3@example.test", "displayName", "X",
                "roles", List.of("EMPLOYEE"), "orgUnitId", UUID.randomUUID().toString()));
        assertThat(foreignOu.status()).isEqualTo(422);
        assertThat(foreignOu.node("errors").get(0).get("code").asText()).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(stripVolatile(foreignOu).get("errors")).isEqualTo(stripVolatile(missingOu).get("errors"));

        // platform admin role / flag cannot be granted by a tenant admin (closed enum, no mass assignment)
        Response invitePlatform = adminA.post(fx.path(a, "/invitations"), Map.of("email", "x4@example.test", "displayName", "X",
                "roles", List.of("PLATFORM_ADMIN")));
        assertThat(invitePlatform.status()).isEqualTo(422);
        assertThat(invitePlatform.node("errors").get(0).get("code").asText()).isEqualTo("INVALID_ENUM");
        UserFx target = fx.member(a, AppRole.EMPLOYEE);
        String v = fx.membershipVersion(a.id(), target.membershipId());
        String url = fx.path(a, "/memberships/") + target.membershipId();
        assertThat(adminA.put(url + "/roles", Map.of("roles", List.of("PLATFORM_ADMIN"), "expectedVersion", v)).status()).isEqualTo(422);
        Response mass = adminA.put(url + "/roles", Map.of("roles", List.of("EMPLOYEE"), "expectedVersion", v, "isPlatformAdmin", true));
        assertThat(mass.status()).isEqualTo(400);
        assertThat(adminA.patch(url, Map.of("isPlatformAdmin", true, "expectedVersion", v)).status()).isEqualTo(400);
        assertThat(jdbc.sql("SELECT is_platform_admin FROM user_account WHERE id = :id").param("id", target.userId()).query(Boolean.class).single()).isFalse();
        assertThat(base).isNotEmpty();
    }

    @Test
    void verticalEscalationIsDenied403_SEC_AUTHZ_02_03_04_06() {
        TenantFx t = fx.tenant();
        UserFx target = fx.member(t, AppRole.EMPLOYEE);
        String v = fx.membershipVersion(t.id(), target.membershipId());
        String url = fx.path(t, "/memberships/") + target.membershipId();
        Map<String, Object> invite = Map.of("email", "esc@example.test", "displayName", "E", "roles", List.of("TENANT_ADMIN"));
        for (AppRole role : List.of(AppRole.EMPLOYEE, AppRole.REVIEWER, AppRole.AUDITOR)) {
            ApiClient c = fx.login(fx.member(t, role));
            String who = role.name();
            assertThat(c.post(fx.path(t, "/invitations"), invite).status()).as(who + " invite").isEqualTo(403);
            assertThat(c.put(url + "/roles", Map.of("roles", List.of("TENANT_ADMIN"), "expectedVersion", v)).status()).as(who + " roles").isEqualTo(403);
            assertThat(c.post(url + "/deactivate", Map.of("expectedVersion", v)).status()).as(who + " deactivate").isEqualTo(403);
            assertThat(c.patch(url, Map.of("employeeRole", "MANAGER", "expectedVersion", v)).status()).as(who + " patch").isEqualTo(403);
            assertThat(c.post(fx.path(t, "/org-units"), Map.of("name", "Hack")).status()).as(who + " org unit").isEqualTo(403);
            assertThat(c.put(fx.path(t, "/employee-roles"), Map.of("codes", List.of("STAFF"), "expectedVersion", "x")).status()).as(who + " grades").isEqualTo(403);
            assertThat(c.get(fx.path(t, "/org-units")).status()).as(who + " may read org units").isEqualTo(200);
            Response denied = c.get("/api/v1/platform/tenants");
            assertThat(denied.status()).as(who + " platform").isEqualTo(403);
            assertThat(denied.code()).isEqualTo("ACCESS_DENIED");
            assertThat(c.post("/api/v1/platform/tenants", Map.of("slug", "abc", "displayName", "x", "defaultCurrency", "CAD", "timeZone", "UTC",
                    "initialAdmin", Map.of("email", "a@b.test", "displayName", "A"))).status()).isEqualTo(403);
        }
        // employee: no membership list / audit; reviewer: directory only, no audit; admin: no financial or auditor-only endpoints
        ApiClient employee = fx.login(fx.member(t, AppRole.EMPLOYEE));
        assertThat(employee.get(fx.path(t, "/memberships")).status()).isEqualTo(403);
        assertThat(employee.get(fx.path(t, "/audit-events")).status()).isEqualTo(403);
        ApiClient reviewer = fx.login(fx.member(t, AppRole.REVIEWER));
        assertThat(reviewer.get(fx.path(t, "/audit-events")).status()).isEqualTo(403);
        Response directory = reviewer.get(fx.path(t, "/memberships"));
        assertThat(directory.status()).isEqualTo(200);
        directory.node("items").forEach(i -> {
            assertThat(i.has("email")).isFalse();
            assertThat(i.has("roles")).isFalse();
        });
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        assertThat(admin.get(fx.path(t, "/expenses/" + UUID.randomUUID() + "/audit-events")).status()).isEqualTo(403);
        // nothing changed
        assertThat(fx.membershipVersion(t.id(), target.membershipId())).isEqualTo(v);
    }

    @Test
    void roleRemovalIsEffectiveOnTheNextRequest_SEC_TEN_13() {
        TenantFx t = fx.tenant();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        UserFx auditor = fx.member(t, AppRole.EMPLOYEE, AppRole.AUDITOR);
        ApiClient c = fx.login(auditor);
        assertThat(c.get(fx.path(t, "/audit-events")).status()).isEqualTo(200);
        Response r = admin.put(fx.path(t, "/memberships/") + auditor.membershipId() + "/roles",
                Map.of("roles", List.of("EMPLOYEE"), "expectedVersion", fx.membershipVersion(t.id(), auditor.membershipId())));
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(c.get(fx.path(t, "/audit-events")).status()).isEqualTo(403);
        assertThat(c.get("/api/v1/me").node("memberships").get(0).get("roles")).hasSize(1);
    }

    @Test
    void deactivatedMembershipIsBlockedOtherTenantWorksAndReactivationRestores_SEC_TEN_13() {
        TenantFx a = fx.tenant();
        TenantFx b = fx.tenant();
        ApiClient admin = fx.login(fx.member(a, AppRole.TENANT_ADMIN));
        UserFx inA = fx.member(a, AppRole.EMPLOYEE);
        fx.addMembership(b, inA, AppRole.EMPLOYEE);
        ApiClient c = fx.login(inA);
        String url = fx.path(a, "/memberships/") + inA.membershipId();
        Response off = admin.post(url + "/deactivate", Map.of("expectedVersion", fx.membershipVersion(a.id(), inA.membershipId())));
        assertThat(off.status()).as(off.raw()).isEqualTo(200);
        assertThat(off.json("status")).isEqualTo("DEACTIVATED");
        assertThat(c.get(fx.path(a, "/me")).status()).isEqualTo(404);
        assertThat(c.get(fx.path(b, "/me")).status()).isEqualTo(200);
        assertThat(c.get("/api/v1/me").node("memberships")).hasSize(1);
        Response on = admin.post(url + "/activate", Map.of("expectedVersion", off.json("version")));
        assertThat(on.status()).as(on.raw()).isEqualTo(200);
        assertThat(c.get(fx.path(a, "/me")).status()).isEqualTo(200);
    }

    @Test
    void suspendedTenantBlocksExistingSessionsWhileOthersWorkAndReactivationRestores_SEC_TEN_11_12() {
        TenantFx a = fx.tenant();
        TenantFx b = fx.tenant();
        UserFx user = fx.member(a, AppRole.EMPLOYEE);
        fx.addMembership(b, user, AppRole.EMPLOYEE);
        ApiClient c = fx.login(user);
        ApiClient platform = fx.login(fx.platformAdmin());
        assertThat(fx.suspend(platform, a).status()).isEqualTo(200);
        Response blocked = c.get(fx.path(a, "/me"));
        assertThat(blocked.status()).isEqualTo(403);
        assertThat(blocked.code()).isEqualTo("TENANT_SUSPENDED");
        assertThat(c.get(fx.path(b, "/me")).status()).isEqualTo(200);
        Response me = c.get("/api/v1/me");
        assertThat(me.node("memberships")).anySatisfy(m -> {
            assertThat(m.get("tenantId").asText()).isEqualTo(a.id().toString());
            assertThat(m.get("tenantStatus").asText()).isEqualTo("SUSPENDED");
        });
        assertThat(fx.activate(platform, a).status()).isEqualTo(200);
        assertThat(c.get(fx.path(a, "/me")).status()).isEqualTo(200);
    }

    @Test
    void platformAdminHasNoImplicitTenantAccess_SEC_AUTHZ_05() {
        TenantFx t = fx.tenant();
        ApiClient platform = fx.login(fx.platformAdmin());
        assertThat(platform.get(fx.path(t, "/memberships")).status()).isEqualTo(404);
        assertThat(platform.get(fx.path(t, "/audit-events")).status()).isEqualTo(404);
        assertThat(platform.get(fx.path(t, "/me")).status()).isEqualTo(404);
        assertThat(platform.get("/api/v1/platform/tenants").status()).isEqualTo(200);
    }

    @Test
    void thereIsNoTenantScopedCredentialReset_SEC_AUTHZ_11() {
        TenantFx t = fx.tenant();
        UserFx target = fx.member(t, AppRole.EMPLOYEE);
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        for (String path : List.of(fx.path(t, "/memberships/") + target.membershipId() + "/credential-reset",
                fx.path(t, "/users/") + target.userId() + "/credential-reset", fx.path(t, "/memberships/") + target.membershipId() + "/password")) {
            assertThat(admin.post(path, Map.of()).status()).as(path).isIn(404, 405);
        }
        Response notPlatform = admin.post("/api/v1/platform/users/" + target.userId() + "/credential-reset", null);
        assertThat(notPlatform.status()).isEqualTo(403);
    }

    @Test
    void compositeForeignKeysRejectCrossTenantReferences_SEC_DB_01() {
        TenantFx a = fx.tenant();
        TenantFx b = fx.tenant();
        ApiClient adminB = fx.login(fx.member(b, AppRole.TENANT_ADMIN));
        UUID ouB = UUID.fromString(orgUnit(adminB, b, "Ops"));
        UserFx u = fx.user();
        Throwable t = org.assertj.core.api.Assertions.catchThrowable(() -> jdbc.sql("""
                INSERT INTO membership (id, tenant_id, user_id, org_unit_id, employee_role_code, status)
                VALUES (:id, :t, :u, :ou, 'STAFF', 'ACTIVE')""")
                .param("id", UUID.randomUUID()).param("t", a.id()).param("u", u.userId()).param("ou", ouB).update());
        assertThat(t).hasRootCauseInstanceOf(SQLException.class);
        assertThat(((SQLException) rootCause(t)).getErrorCode()).isEqualTo(547); // FK violation
    }

    @Test
    void employeeRolesAreListedAndReplacedWithInUseProtection() {
        TenantFx t = fx.tenant();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        Response list = admin.get(fx.path(t, "/employee-roles"));
        assertThat(list.node("codes")).extracting(n -> n.asText()).containsExactly("STAFF", "MANAGER", "EXECUTIVE");
        Response added = admin.put(fx.path(t, "/employee-roles"), Map.of("codes", List.of("STAFF", "MANAGER", "EXECUTIVE", "INTERN"),
                "expectedVersion", list.json("version")));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
        assertThat(added.node("codes")).hasSize(4);
        // STAFF is referenced by the admin's own membership: removal refused
        Response refused = admin.put(fx.path(t, "/employee-roles"), Map.of("codes", List.of("MANAGER", "EXECUTIVE", "INTERN"),
                "expectedVersion", added.json("version")));
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("CATEGORY_IN_USE");
        Response removed = admin.put(fx.path(t, "/employee-roles"), Map.of("codes", List.of("STAFF", "MANAGER", "EXECUTIVE"),
                "expectedVersion", added.json("version")));
        assertThat(removed.status()).isEqualTo(200);
        assertThat(admin.put(fx.path(t, "/employee-roles"), Map.of("codes", List.of("STAFF"), "expectedVersion", "stale")).code()).isEqualTo("STALE_VERSION");
        assertThat(fx.login(fx.member(t, AppRole.EMPLOYEE)).get(fx.path(t, "/employee-roles")).status()).isEqualTo(200); // CATEGORY_VIEW
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }
}
