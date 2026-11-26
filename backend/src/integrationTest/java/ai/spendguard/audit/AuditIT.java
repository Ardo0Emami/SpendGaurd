package ai.spendguard.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.Fixtures;
import ai.spendguard.support.TestDatabase;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Audit: append-only (SEC-AUD-01), no mutation endpoints (02), atomicity (03), independent DENIED/CONFLICT (04), read scoping (AUTHZ-15, 19). */
class AuditIT extends ApiIntegrationTest {

    @Autowired AuditService audit;
    @Autowired TransactionTemplate tx;

    private static Throwable root(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t;
    }

    private int count(String sql, Object... params) {
        var s = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) {
            s = s.param("p" + i, params[i]);
        }
        return s.query(Integer.class).single();
    }

    @Test
    void theApplicationLoginCannotUpdateOrDeleteAuditRows_SEC_AUD_01() {
        TenantFx t = fx.tenant();
        audit.record(AuditEntry.system(t.id(), "TENANT", t.id(), "TENANT_UPDATED"));
        for (String sql : List.of("UPDATE audit_event SET action = 'TAMPERED' WHERE tenant_id = :p0", "DELETE FROM audit_event WHERE tenant_id = :p0")) {
            Throwable e = catchThrowable(() -> jdbc.sql(sql.replace(":p0", ":t")).param("t", t.id()).update());
            assertThat(e).as(sql).isNotNull();
            assertThat(root(e)).isInstanceOfSatisfying(SQLException.class, s -> assertThat(s.getErrorCode()).isEqualTo(229)); // permission denied
        }
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND action = 'TENANT_UPDATED'", t.id())).isOne();
    }

    @Test
    void thereIsNoRouteThatWritesAuditEventsAndEmployeesAndReviewersCannotRead_SEC_AUD_02() {
        TenantFx t = fx.tenant();
        UUID someId = UUID.randomUUID();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        for (String path : List.of(fx.path(t, "/audit-events"), fx.path(t, "/audit-events/") + someId)) {
            assertThat(admin.post(path, Map.of("action", "X")).status()).as("POST " + path).isIn(404, 405);
            assertThat(admin.put(path, Map.of("action", "X")).status()).as("PUT " + path).isIn(404, 405);
            assertThat(admin.patch(path, Map.of("action", "X")).status()).as("PATCH " + path).isIn(404, 405);
            assertThat(admin.delete(path).status()).as("DELETE " + path).isIn(404, 405);
        }
        for (AppRole role : List.of(AppRole.EMPLOYEE, AppRole.REVIEWER)) {
            ApiClient c = fx.login(fx.member(t, role));
            assertThat(c.get(fx.path(t, "/audit-events")).status()).as(role.name()).isEqualTo(403);
        }
    }

    @Test
    void stateChangeAndItsAuditEventCommitOrRollBackTogether_SEC_AUD_03() throws Exception {
        TenantFx t = fx.tenant();
        UserFx admin = fx.member(t, AppRole.TENANT_ADMIN);
        UserFx target = fx.member(t, AppRole.EMPLOYEE);
        ApiClient c = fx.login(admin);
        String version = fx.membershipVersion(t.id(), target.membershipId());
        // fault injection: the audit insert of a role grant in this tenant fails (test-only trigger created by the owner login)
        try (var owner = TestDatabase.ownerPool(ApiIntegrationTest.DATABASE).getConnection(); var st = owner.createStatement()) {
            st.execute("CREATE TRIGGER TR_test_fail_role_granted ON audit_event AFTER INSERT AS "
                    + "IF EXISTS (SELECT 1 FROM inserted WHERE action = 'ROLE_GRANTED' AND tenant_id = '" + t.id() + "') THROW 51000, 'injected audit failure', 1;");
            try {
                Response r = c.put(fx.path(t, "/memberships/") + target.membershipId() + "/roles",
                        Map.of("roles", List.of("EMPLOYEE", "REVIEWER"), "expectedVersion", version));
                assertThat(r.status()).isEqualTo(500);
                assertThat(r.code()).isEqualTo("INTERNAL_ERROR");
                assertThat(r.raw()).doesNotContain("injected").doesNotContain("SQLServer").doesNotContain("Exception");
            } finally {
                st.execute("DROP TRIGGER TR_test_fail_role_granted");
            }
        }
        // no state change without audit ...
        assertThat(count("SELECT COUNT(*) FROM membership_role WHERE membership_id = :p0 AND role = 'REVIEWER'", target.membershipId())).isZero();
        assertThat(fx.membershipVersion(t.id(), target.membershipId())).isEqualTo(version);
        // ... and no audit claiming a change that was rolled back
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND action = 'ROLE_GRANTED'", t.id())).isZero();
        // trigger gone: the same request now succeeds and is audited exactly once
        Response ok = c.put(fx.path(t, "/memberships/") + target.membershipId() + "/roles",
                Map.of("roles", List.of("EMPLOYEE", "REVIEWER"), "expectedVersion", version));
        assertThat(ok.status()).isEqualTo(200);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND action = 'ROLE_GRANTED'", t.id())).isOne();
    }

    @Test
    void deniedAndConflictEventsSurviveTheRollbackOfTheFailedOperation_SEC_AUD_04() {
        TenantFx t = fx.tenant();
        UUID resource = UUID.randomUUID();
        UUID actor = fx.user().userId();
        Throwable e = catchThrowable(() -> tx.executeWithoutResult(s -> {
            audit.record(AuditEntry.user(t.id(), actor, "MEMBERSHIP", resource, "ROLE_GRANTED"));
            audit.recordIndependent(AuditEntry.user(t.id(), actor, "MEMBERSHIP", resource, "ROLE_GRANTED").outcome(AuditEntry.Outcome.DENIED));
            throw new IllegalStateException("operation failed");
        }));
        assertThat(e).hasMessage("operation failed");
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = :p0 AND outcome = 'SUCCESS'", resource)).as("success rolled back").isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = :p0 AND outcome = 'DENIED'", resource)).as("denial kept").isOne();
    }

    @Test
    void aPermissionDenialIsAuditedAsDeniedNeverAsSuccess_SEC_AUD_04() {
        TenantFx t = fx.tenant();
        UserFx employee = fx.member(t, AppRole.EMPLOYEE);
        ApiClient c = fx.login(employee);
        assertThat(c.post(fx.path(t, "/invitations"), Map.of("email", "denied@example.test", "displayName", "D", "roles", List.of("EMPLOYEE"))).status())
                .isEqualTo(403);
        assertThat(c.get(fx.path(t, "/audit-events")).status()).isEqualTo(403);
        assertThat(count("""
                SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND actor_id = :p1 AND action = 'ACCESS_DENIED' AND outcome = 'DENIED'
                AND details_json LIKE '%MEMBERSHIP_MANAGE%'""", t.id(), employee.userId())).isOne();
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND outcome = 'DENIED' AND details_json LIKE '%AUDIT_READ_ADMIN%'", t.id())).isOne();
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0 AND action = 'INVITATION_ISSUED'", t.id())).isZero();
        assertThat(count("SELECT COUNT(*) FROM membership WHERE tenant_id = :p0 AND status = 'INVITED'", t.id())).isZero();
    }

    @Test
    void tenantAdminReadsAdministrativeTypesOnlyAndAuditorReadsEverything_SEC_AUTHZ_19() {
        TenantFx t = fx.tenant();
        ApiClient admin = fx.login(fx.member(t, AppRole.TENANT_ADMIN));
        UserFx auditorUser = fx.member(t, AppRole.AUDITOR);
        ApiClient auditor = fx.login(auditorUser);
        admin.post(fx.path(t, "/org-units"), Map.of("name", "Ops"));
        fx.invite(admin, t, "someone@example.test", "EMPLOYEE");
        UUID expense = UUID.randomUUID();
        audit.record(AuditEntry.user(t.id(), auditorUser.userId(), "EXPENSE", expense, "EXPENSE_APPROVED").expense(expense, 1));
        audit.record(AuditEntry.user(t.id(), auditorUser.userId(), "POLICY_VERSION", UUID.randomUUID(), "POLICY_VERSION_PUBLISHED"));

        Response forAdmin = admin.get(fx.path(t, "/audit-events"));
        assertThat(forAdmin.status()).isEqualTo(200);
        Set<String> adminTypes = new HashSet<>();
        forAdmin.node("items").forEach(i -> adminTypes.add(i.get("resourceType").asText()));
        assertThat(adminTypes).isNotEmpty().doesNotContain("EXPENSE").contains("ORG_UNIT", "INVITATION", "MEMBERSHIP", "POLICY_VERSION");
        assertThat(admin.get(fx.path(t, "/audit-events?resourceType=EXPENSE")).node("items")).isEmpty();
        assertThat(admin.get(fx.path(t, "/audit-events?resourceId=" + expense)).node("items")).isEmpty();
        assertThat(admin.get(fx.path(t, "/audit-events?resourceType=ORG_UNIT")).node("items")).hasSize(1);

        Response forAuditor = auditor.get(fx.path(t, "/audit-events"));
        Set<String> all = new HashSet<>();
        forAuditor.node("items").forEach(i -> all.add(i.get("resourceType").asText()));
        assertThat(all).contains("EXPENSE", "ORG_UNIT", "POLICY_VERSION");
        assertThat(auditor.get(fx.path(t, "/audit-events?resourceType=EXPENSE")).node("items")).hasSize(1);
        var event = auditor.get(fx.path(t, "/audit-events?action=EXPENSE_APPROVED")).node("items").get(0);
        assertThat(event.fieldNames()).toIterable().contains("id", "occurredAt", "actorType", "actorId", "tenantId", "resourceType", "resourceId", "action",
                "expenseId", "revisionNo", "outcome", "correlationId");
        assertThat(event.get("occurredAt").asText()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");
        assertThat(event.get("expenseId").asText()).isEqualTo(expense.toString());
        assertThat(event.get("revisionNo").asInt()).isEqualTo(1);
    }

    @Test
    void auditListPaginatesByCursorNewestFirstWithFilters() {
        TenantFx t = fx.tenant();
        UserFx auditorUser = fx.member(t, AppRole.AUDITOR);
        ApiClient auditor = fx.login(auditorUser);
        for (int i = 0; i < 7; i++) {
            audit.record(AuditEntry.user(t.id(), auditorUser.userId(), "EXPENSE", UUID.randomUUID(), "EXPENSE_CREATED"));
        }
        audit.recordIndependent(AuditEntry.user(t.id(), auditorUser.userId(), "EXPENSE", UUID.randomUUID(), "DECISION_DENIED").outcome(AuditEntry.Outcome.DENIED));
        List<String> ids = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            Response r = auditor.get(fx.path(t, "/audit-events?limit=3" + (cursor == null ? "" : "&cursor=" + cursor)));
            assertThat(r.status()).as(r.raw()).isEqualTo(200);
            r.node("items").forEach(i -> ids.add(i.get("id").asText()));
            cursor = r.node("nextCursor") == null || r.node("nextCursor").isNull() ? null : r.node("nextCursor").asText();
            pages++;
        } while (cursor != null && pages < 10);
        assertThat(pages).isEqualTo(3);
        assertThat(ids).hasSize(8).doesNotHaveDuplicates();
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE tenant_id = :p0", t.id())).isEqualTo(8);
        assertThat(auditor.get(fx.path(t, "/audit-events?outcome=DENIED")).node("items")).hasSize(1);
        assertThat(auditor.get(fx.path(t, "/audit-events?actorId=" + auditorUser.userId() + "&action=EXPENSE_CREATED&limit=200")).node("items")).hasSize(7);
        assertThat(auditor.get(fx.path(t, "/audit-events?from=" + Instant.now().plusSeconds(3600))).node("items")).isEmpty();
        assertThat(auditor.get(fx.path(t, "/audit-events?limit=100000")).status()).isEqualTo(200);
        assertThat(auditor.get(fx.path(t, "/audit-events?cursor=tampered.cursor")).code()).isEqualTo("INVALID_CURSOR");
        assertThat(auditor.get(fx.path(t, "/audit-events?from=yesterday")).code()).isEqualTo("MALFORMED_REQUEST");
        assertThat(auditor.get(fx.path(t, "/audit-events?sort=action")).code()).isEqualTo("UNKNOWN_PARAMETER");
    }

    @Test
    void expenseJourneyIsAuditorOnlyOldestFirstAndHidesDraftsAndForeignExpenses_SEC_AUTHZ_15() {
        TenantFx t = fx.tenant();
        TenantFx other = fx.tenant();
        UserFx owner = fx.member(t, AppRole.EMPLOYEE);
        UserFx auditorUser = fx.member(t, AppRole.AUDITOR);
        Fixtures rows = new Fixtures(jdbc);
        Fixtures.Submitted s = rows.submittedExpense(t.id(), owner.membershipId(), "hilton toronto", java.time.LocalDate.of(2026, 11, 20), new java.math.BigDecimal("120.00"), "NO_MATCH");
        audit.record(AuditEntry.user(t.id(), owner.userId(), "EXPENSE", s.expenseId(), "EXPENSE_SUBMITTED").expense(s.expenseId(), 1));
        audit.record(AuditEntry.system(t.id(), "POLICY_ASSESSMENT", s.policyAssessmentId(), "POLICY_ASSESSED").expense(s.expenseId(), 1));
        audit.record(AuditEntry.user(t.id(), owner.userId(), "EXPENSE", s.expenseId(), "EXPENSE_RESUBMITTED").expense(s.expenseId(), 2));
        String path = fx.path(t, "/expenses/") + s.expenseId() + "/audit-events";

        ApiClient auditor = fx.login(auditorUser);
        Response r = auditor.get(path);
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        assertThat(r.node("items")).extracting(n -> n.get("action").asText()).containsExactly("EXPENSE_SUBMITTED", "POLICY_ASSESSED", "EXPENSE_RESUBMITTED");
        assertThat(auditor.get(path + "?revisionNo=2").node("items")).hasSize(1);
        assertThat(auditor.get(path + "?limit=2").node("nextCursor").asText()).isNotBlank();
        // REVIEWER, TENANT_ADMIN, EMPLOYEE (even the owner): 403
        for (AppRole role : List.of(AppRole.REVIEWER, AppRole.TENANT_ADMIN, AppRole.EMPLOYEE)) {
            assertThat(fx.login(fx.member(t, role)).get(path).status()).as(role.name()).isEqualTo(403);
        }
        assertThat(fx.login(owner).get(path).status()).isEqualTo(403);
        // unknown, foreign-tenant and draft expenses are 404 for the auditor
        assertThat(auditor.get(fx.path(t, "/expenses/") + UUID.randomUUID() + "/audit-events").status()).isEqualTo(404);
        assertThat(auditor.get(fx.path(t, "/expenses/not-a-uuid/audit-events")).status()).isEqualTo(404);
        UserFx foreignOwner = fx.member(other, AppRole.EMPLOYEE);
        Fixtures.Submitted foreign = rows.submittedExpense(other.id(), foreignOwner.membershipId(), "hilton", java.time.LocalDate.of(2026, 11, 20), new java.math.BigDecimal("5.00"), "NO_MATCH");
        assertThat(auditor.get(fx.path(t, "/expenses/") + foreign.expenseId() + "/audit-events").status()).isEqualTo(404);
        UUID draft = UUID.randomUUID();
        jdbc.sql("INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no) VALUES (:id, :t, :m, 'DRAFT', 1)")
                .param("id", draft).param("t", t.id()).param("m", owner.membershipId()).update();
        audit.record(AuditEntry.user(t.id(), owner.userId(), "EXPENSE", draft, "EXPENSE_CREATED").expense(draft, 1));
        assertThat(auditor.get(fx.path(t, "/expenses/") + draft + "/audit-events").status()).isEqualTo(404);
    }
}
