package ai.spendguard.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Membership administration, the last-admin rule (SEC-AUTHZ-10), scope limits, privilege-change audit (SEC-AUTHZ-12), org units. */
class MembershipAdminIT extends ApiIntegrationTest {

    @Autowired Authorizer authorizer;

    private String url(TenantFx t, UserFx u) {
        return fx.path(t, "/memberships/") + u.membershipId();
    }

    private String version(TenantFx t, UserFx u) {
        return fx.membershipVersion(t.id(), u.membershipId());
    }

    private int count(String sql, Object... params) {
        var s = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) {
            s = s.param("p" + i, params[i]);
        }
        return s.query(Integer.class).single();
    }

    @Test
    void theLastTenantAdminCannotBeDemotedOrDeactivatedEvenByThemselves_SEC_AUTHZ_10() {
        TenantFx t = fx.tenant();
        UserFx only = fx.member(t, AppRole.TENANT_ADMIN, AppRole.EMPLOYEE);
        ApiClient c = fx.login(only);
        Response demote = c.put(url(t, only) + "/roles", Map.of("roles", List.of("EMPLOYEE"), "expectedVersion", version(t, only)));
        assertThat(demote.status()).isEqualTo(409);
        assertThat(demote.code()).isEqualTo("LAST_TENANT_ADMIN");
        Response off = c.post(url(t, only) + "/deactivate", Map.of("expectedVersion", version(t, only)));
        assertThat(off.status()).isEqualTo(409);
        assertThat(off.code()).isEqualTo("LAST_TENANT_ADMIN");
        assertThat(count("SELECT COUNT(*) FROM membership_role WHERE membership_id = :p0 AND role = 'TENANT_ADMIN'", only.membershipId())).isOne();
        // the refused attempts are audited as independent CONFLICT events (the transaction itself rolled back)
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND outcome = 'CONFLICT' AND details_json LIKE '%LAST_TENANT_ADMIN%'", t.id()))
                .isEqualTo(2);

        // with a second ACTIVE admin the first may step down; then the second is protected
        UserFx second = fx.member(t, AppRole.TENANT_ADMIN);
        Response ok = c.put(url(t, only) + "/roles", Map.of("roles", List.of("EMPLOYEE"), "expectedVersion", version(t, only)));
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        ApiClient c2 = fx.login(second);
        assertThat(c2.post(url(t, second) + "/deactivate", Map.of("expectedVersion", version(t, second))).code()).isEqualTo("LAST_TENANT_ADMIN");
        // an INVITED admin does not count as an active admin
        fx.invite(c2, t, TestFixtures.newEmail(), "TENANT_ADMIN");
        assertThat(c2.put(url(t, second) + "/roles", Map.of("roles", List.of("EMPLOYEE"), "expectedVersion", version(t, second))).code())
                .isEqualTo("LAST_TENANT_ADMIN");
    }

    @Test
    void twoAdminsRemovingEachOtherConcurrentlyLeaveAtLeastOneAdmin_SEC_AUTHZ_10() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 6; round++) {
                TenantFx t = fx.tenant();
                UserFx a = fx.member(t, AppRole.TENANT_ADMIN);
                UserFx b = fx.member(t, AppRole.TENANT_ADMIN);
                ApiClient ca = fx.login(a);
                ApiClient cb = fx.login(b);
                String va = version(t, a);
                String vb = version(t, b);
                boolean deactivate = round % 2 == 0;
                CountDownLatch go = new CountDownLatch(1);
                CompletableFuture<Response> f1 = CompletableFuture.supplyAsync(() -> removeAdmin(go, ca, t, b, vb, deactivate), pool);
                CompletableFuture<Response> f2 = CompletableFuture.supplyAsync(() -> removeAdmin(go, cb, t, a, va, deactivate), pool);
                go.countDown();
                List<Integer> statuses = List.of(f1.get().status(), f2.get().status());
                assertThat(statuses).as("round " + round).containsExactlyInAnyOrder(200, 409);
                assertThat(count("""
                        SELECT COUNT(*) FROM membership_role r JOIN membership m ON m.id = r.membership_id
                        WHERE r.tenant_id = :p0 AND r.role = 'TENANT_ADMIN' AND m.status = 'ACTIVE'""", t.id())).as("round " + round).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private Response removeAdmin(CountDownLatch go, ApiClient actor, TenantFx t, UserFx target, String targetVersion, boolean deactivate) {
        try {
            go.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return deactivate ? actor.post(url(t, target) + "/deactivate", Map.of("expectedVersion", targetVersion))
                : actor.put(url(t, target) + "/roles", Map.of("roles", List.of("EMPLOYEE"), "expectedVersion", targetVersion));
    }

    @Test
    void everyPrivilegeChangeIsAuditedWithActorTargetAndBeforeAfter_SEC_AUTHZ_12() {
        TenantFx t = fx.tenant();
        UserFx adminUser = fx.member(t, AppRole.TENANT_ADMIN);
        ApiClient admin = fx.login(adminUser);
        UserFx target = fx.member(t, AppRole.EMPLOYEE);
        Response roles = admin.put(url(t, target) + "/roles", Map.of("roles", List.of("EMPLOYEE", "REVIEWER"), "expectedVersion", version(t, target)));
        assertThat(roles.status()).as(roles.raw()).isEqualTo(200);
        assertThat(roles.node("roles")).extracting(n -> n.asText()).containsExactlyInAnyOrder("EMPLOYEE", "REVIEWER");
        Response unit = admin.post(fx.path(t, "/org-units"), Map.of("name", "Sales"));
        Response patched = admin.patch(url(t, target), Map.of("orgUnitId", unit.json("id"), "employeeRole", "MANAGER", "expectedVersion", roles.json("version")));
        assertThat(patched.status()).as(patched.raw()).isEqualTo(200);
        assertThat(patched.json("employeeRole")).isEqualTo("MANAGER");
        assertThat(patched.json("orgUnitId")).isEqualTo(unit.json("id"));
        Response off = admin.post(url(t, target) + "/deactivate", Map.of("reason", "left the company", "expectedVersion", patched.json("version")));
        Response on = admin.post(url(t, target) + "/activate", Map.of("expectedVersion", off.json("version")));
        Response revoke = admin.put(url(t, target) + "/roles", Map.of("roles", List.of("EMPLOYEE"), "expectedVersion", on.json("version")));
        assertThat(revoke.status()).as(revoke.raw()).isEqualTo(200);

        for (String action : List.of("ROLE_GRANTED", "ROLE_REVOKED", "MEMBERSHIP_UPDATED", "MEMBERSHIP_DEACTIVATED", "MEMBERSHIP_REACTIVATED")) {
            assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND resource_id = :p1 AND action = :p2 AND actor_id = :p3 AND outcome = 'SUCCESS'",
                    t.id(), target.membershipId(), action, adminUser.userId())).as(action).isEqualTo(1);
        }
        Response events = admin.get(fx.path(t, "/audit-events?action=ROLE_GRANTED,ROLE_REVOKED&resourceId=" + target.membershipId()));
        assertThat(events.node("items")).hasSize(2);
        var granted = events.node("items").get(1); // newest first: REVOKED then GRANTED
        assertThat(granted.get("action").asText()).isEqualTo("ROLE_GRANTED");
        assertThat(granted.get("before").get("roles")).extracting(n -> n.asText()).containsExactly("EMPLOYEE");
        assertThat(granted.get("after").get("roles")).extracting(n -> n.asText()).containsExactly("EMPLOYEE", "REVIEWER");
        assertThat(events.raw()).doesNotContain("@example.test"); // no email addresses in audit payloads
        // stale version and unknown grade
        assertThat(admin.patch(url(t, target), Map.of("employeeRole", "STAFF", "expectedVersion", "0")).code()).isEqualTo("STALE_VERSION");
        Response badGrade = admin.patch(url(t, target), Map.of("employeeRole", "NOPE", "expectedVersion", version(t, target)));
        assertThat(badGrade.status()).isEqualTo(422);
        assertThat(badGrade.node("errors").get(0).get("code").asText()).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(admin.post(url(t, target) + "/activate", Map.of("expectedVersion", version(t, target))).code()).isEqualTo("INVALID_STATE_TRANSITION");
    }

    @Test
    void grantingBeyondOwnScopeIsBlockedAndAuditedAsDenied() {
        TenantFx t = fx.tenant();
        UUID reviewerUser = UUID.randomUUID();
        TenantContext notAnAdmin = new TenantContext(t.id(), t.slug(), "x", ZoneId.of("UTC"), "CAD", reviewerUser, UUID.randomUUID(),
                Set.of(AppRole.REVIEWER), null, "STAFF");
        assertThatThrownBy(() -> authorizer.assertCanGrant(notAnAdmin, List.of(AppRole.EMPLOYEE, AppRole.TENANT_ADMIN)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.SCOPE_EXCEEDED));
        authorizer.assertCanGrant(notAnAdmin, List.of(AppRole.EMPLOYEE)); // within scope: fine
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND outcome = 'DENIED' AND action = 'ACCESS_DENIED' AND details_json LIKE '%GRANT_BEYOND_SCOPE%'",
                t.id())).isOne();
    }

    @Test
    void membershipListSupportsFiltersSortingPagingAndRejectsUnknownParameters() {
        TenantFx t = fx.tenant();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        fx.member(t, AppRole.REVIEWER);
        fx.member(t, AppRole.REVIEWER);
        fx.member(t, AppRole.EMPLOYEE);
        fx.invite(admin, t, TestFixtures.newEmail(), "EMPLOYEE");
        assertThat(admin.get(fx.path(t, "/memberships")).node("totalItems").asInt()).isEqualTo(5);
        assertThat(admin.get(fx.path(t, "/memberships?role=REVIEWER")).node("items")).hasSize(2);
        assertThat(admin.get(fx.path(t, "/memberships?status=INVITED")).node("items")).hasSize(1);
        assertThat(admin.get(fx.path(t, "/memberships?status=ACTIVE,INVITED")).node("items")).hasSize(5);
        Response paged = admin.get(fx.path(t, "/memberships?size=2&page=1&sort=createdAt,desc"));
        assertThat(paged.node("items")).hasSize(2);
        assertThat(paged.node("totalPages").asInt()).isEqualTo(3);
        assertThat(admin.get(fx.path(t, "/memberships?size=5000")).node("size").asInt()).isEqualTo(100);
        assertThat(admin.get(fx.path(t, "/memberships?sort=password_hash")).code()).isEqualTo("INVALID_SORT");
        assertThat(admin.get(fx.path(t, "/memberships?tenantId=" + UUID.randomUUID())).code()).isEqualTo("UNKNOWN_PARAMETER");
        assertThat(admin.get(fx.path(t, "/memberships?q=%27%3B%20DROP%20TABLE%20membership%3B--")).node("items")).isEmpty(); // SQLi payload: just no match
        Response invited = admin.get(fx.path(t, "/memberships?status=INVITED"));
        assertThat(invited.node("items").get(0).get("invitationStatus").asText()).isEqualTo("VALID");
        assertThat(admin.get(fx.path(t, "/memberships/not-a-uuid")).status()).isEqualTo(404);
    }

    @Test
    void orgUnitsFormATreeWithUniqueNamesCycleProtectionAndSoftDelete() {
        TenantFx t = fx.tenant();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        Response root = admin.post(fx.path(t, "/org-units"), Map.of("name", "Sales"));
        Response child = admin.post(fx.path(t, "/org-units"), Map.of("name", "East", "parentId", root.json("id")));
        assertThat(root.status()).isEqualTo(201);
        assertThat(child.status()).isEqualTo(201);
        assertThat(admin.post(fx.path(t, "/org-units"), Map.of("name", "East", "parentId", root.json("id"))).code()).isEqualTo("DUPLICATE_RESOURCE");
        assertThat(admin.post(fx.path(t, "/org-units"), Map.of("name", "Sales")).code()).isEqualTo("DUPLICATE_RESOURCE");
        Response tree = admin.get(fx.path(t, "/org-units?tree=true"));
        assertThat(tree.node("items")).hasSize(1);
        assertThat(tree.node("items").get(0).get("children")).hasSize(1);
        assertThat(tree.node("items").get(0).get("children").get(0).get("name").asText()).isEqualTo("East");
        assertThat(admin.get(fx.path(t, "/org-units?parentId=" + root.json("id"))).node("items")).hasSize(1);
        // cycle: moving the root under its own child
        Response cycle = admin.put(fx.path(t, "/org-units/") + root.json("id"), Map.of("name", "Sales", "parentId", child.json("id"), "expectedVersion", root.json("version")));
        assertThat(cycle.status()).isEqualTo(409);
        assertThat(cycle.code()).isEqualTo("ORG_UNIT_CYCLE");
        assertThat(admin.put(fx.path(t, "/org-units/") + root.json("id"), Map.of("name", "Sales", "parentId", root.json("id"), "expectedVersion", root.json("version"))).code())
                .isEqualTo("ORG_UNIT_CYCLE");
        Response renamed = admin.put(fx.path(t, "/org-units/") + child.json("id"), Map.of("name", "East Coast", "parentId", root.json("id"), "expectedVersion", child.json("version")));
        assertThat(renamed.status()).as(renamed.raw()).isEqualTo(200);
        assertThat(admin.put(fx.path(t, "/org-units/") + child.json("id"), Map.of("name", "X", "parentId", root.json("id"), "expectedVersion", child.json("version"))).code())
                .isEqualTo("STALE_VERSION");
        // not empty while it has children or members
        assertThat(admin.delete(fx.path(t, "/org-units/") + root.json("id")).code()).isEqualTo("ORG_UNIT_NOT_EMPTY");
        assertThat(admin.delete(fx.path(t, "/org-units/") + child.json("id")).status()).isEqualTo(204);
        assertThat(admin.get(fx.path(t, "/org-units/") + child.json("id")).status()).isEqualTo(404);
        assertThat(admin.delete(fx.path(t, "/org-units/") + root.json("id")).status()).isEqualTo(204);
        assertThat(admin.get(fx.path(t, "/org-units?tree=true")).node("items")).isEmpty();
        for (String action : List.of("ORG_UNIT_CREATED", "ORG_UNIT_UPDATED", "ORG_UNIT_DELETED")) {
            assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND action = :p1", t.id(), action)).as(action).isGreaterThanOrEqualTo(1);
        }
    }
}
