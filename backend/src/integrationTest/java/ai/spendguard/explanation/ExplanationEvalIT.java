package ai.spendguard.explanation;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** Integration-level evaluation cases of 09 section 11.2: E15, E18, E30, E31 (plus late responses). */
class ExplanationEvalIT extends ExplanationItBase {

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void e15DerivedCurrentnessWithoutAnyWrite() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        Response first = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(first.node("current").asBoolean()).isTrue();
        UUID ml2 = seed.resubmit(tenant, owner, e, "500.00");
        int before = rows(e.expenseId());
        // revision 1 is superseded: retrievable, stale, not current; no request for it any more
        Response list1 = reviewerClient.get(explanations(e.expenseId(), 1));
        assertThat(list1.node("items").get(0).get("current").asBoolean()).isFalse();
        assertThat(list1.node("items").get(0).get("stale").asBoolean()).isTrue();
        assertThat(list1.node("items").get(0).get("staleReason").asText()).isEqualTo("REVISION_SUPERSEDED");
        assertThat(reviewerClient.get(fx.path(tenant, "/explanations/" + first.json("id"))).json("staleReason")).isEqualTo("REVISION_SUPERSEDED");
        assertThat(reviewerClient.get(explanations(e.expenseId(), 1) + "/current").status()).isEqualTo(404);
        Response gone = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(gone.status()).isEqualTo(409);
        assertThat(gone.code()).isEqualTo("REVISION_NOT_CURRENT");
        // revision 2: own explanation, current
        Response second = reviewerClient.post(explanations(e.expenseId(), 2), null);
        assertThat(second.status()).isEqualTo(201);
        assertThat(second.node("current").asBoolean()).isTrue();
        assertThat(second.node("revisionNo").asInt()).isEqualTo(2);
        assertThat(reviewerClient.get(explanations(e.expenseId(), 2) + "/current").json("id")).isEqualTo(second.json("id"));
        // an ML reassessment of revision 2 changes the recomputed hash: not current, evidence changed, nothing written
        UUID rev2 = jdbc.sql("SELECT id FROM expense_revision WHERE expense_id = :e AND revision_no = 2").param("e", e.expenseId()).query(UUID.class).single();
        seed.reassessMl(tenant, e, ml2, rev2, "ELEVATED", "0.950000");
        int rowsBefore = rows(e.expenseId());
        Response after = reviewerClient.get(fx.path(tenant, "/explanations/" + second.json("id")));
        assertThat(after.node("current").asBoolean()).isFalse();
        assertThat(after.node("stale").asBoolean()).isTrue();
        assertThat(after.json("staleReason")).isEqualTo("EVIDENCE_CHANGED");
        assertThat(reviewerClient.get(explanations(e.expenseId(), 2) + "/current").status()).isEqualTo(404);
        assertThat(rows(e.expenseId())).isEqualTo(rowsBefore).isEqualTo(before + 1);
        // Regenerate is a plain new POST
        Response regenerated = reviewerClient.post(explanations(e.expenseId(), 2), null);
        assertThat(regenerated.status()).isEqualTo(201);
        assertThat(regenerated.node("current").asBoolean()).isTrue();
        assertThat(regenerated.json("id")).isNotEqualTo(second.json("id"));
    }

    @Test
    void lateResponseAfterResubmissionIsNotCurrent() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setHook(() -> seed.resubmit(tenant, owner, e, "500.00"));
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json("status")).isEqualTo("GENERATED");
        assertThat(r.node("current").asBoolean()).isFalse();
        assertThat(r.json("staleReason")).isEqualTo("REVISION_SUPERSEDED");
    }

    @Test
    void lateResponseAfterMlChangeIsNotCurrent() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setHook(() -> seed.reassessMl(tenant, e, e.ml1(), e.revision1(), "ELEVATED", "0.900000"));
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.json("status")).isEqualTo("GENERATED");
        assertThat(r.node("current").asBoolean()).isFalse();
        assertThat(r.json("staleReason")).isEqualTo("EVIDENCE_CHANGED");
    }

    @Test
    void e18ConcurrentIdenticalRequestsCollapseToOneProviderCall() throws Exception {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setHook(() -> sleep(500));
        var pool = Executors.newFixedThreadPool(5);
        List<CompletableFuture<Response>> futures = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ApiClient c = reviewerClient.copy();
            futures.add(CompletableFuture.supplyAsync(() -> c.post(explanations(e.expenseId(), 1), null), pool));
        }
        List<Integer> statuses = new ArrayList<>();
        for (var f : futures) {
            statuses.add(f.get().status());
        }
        pool.shutdown();
        assertThat(fake.calls()).isEqualTo(1);
        assertThat(statuses).containsOnlyOnce(201).filteredOn(s -> s == 200).hasSize(4);
        assertThat(rows(e.expenseId())).isEqualTo(1);
        // sequential: cached
        fake.setHook(null);
        assertThat(reviewerClient.post(explanations(e.expenseId(), 1), null).status()).isEqualTo(200);
        assertThat(fake.calls()).isEqualTo(1);
        // an ML result changes the hash: the old row is no longer current and a new request calls the provider once
        seed.reassessMl(tenant, e, e.ml1(), e.revision1(), "ELEVATED", "0.910000");
        Response fresh = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(fresh.status()).isEqualTo(201);
        assertThat(fake.calls()).isEqualTo(2);
        assertThat(rows(e.expenseId())).isEqualTo(2);
        assertThat(reviewerClient.get(explanations(e.expenseId(), 1)).node("items").get(1).get("current").asBoolean()).isFalse();
    }

    @Test
    void e30MembershipDeactivatedDuringGeneration() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setHook(() -> jdbc.sql("UPDATE membership SET status = 'DEACTIVATED', deactivated_at = SYSUTCDATETIME() WHERE id = :m").param("m", reviewer.membershipId()).update());
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(404);
        assertDiscarded(e.expenseId());
    }

    @Test
    void e30RoleRemovedDuringGeneration() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setHook(() -> jdbc.sql("DELETE FROM membership_role WHERE membership_id = :m").param("m", reviewer.membershipId()).update());
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.code()).isEqualTo("ACCESS_DENIED");
        assertDiscarded(e.expenseId());
    }

    @Test
    void e30TenantSuspendedDuringGeneration() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setHook(() -> jdbc.sql("UPDATE tenant SET status = 'SUSPENDED', status_changed_at = SYSUTCDATETIME() WHERE id = :t").param("t", tenant.id()).update());
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.code()).isEqualTo("TENANT_SUSPENDED");
        assertDiscarded(e.expenseId());
    }

    private void assertDiscarded(UUID expenseId) {
        assertThat(rows(expenseId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM explanation WHERE expense_id = :p0 AND status = 'UNAVAILABLE' "
                + "AND error_code = 'ACCESS_REVOKED_DURING_GENERATION' AND output_json IS NULL", expenseId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM explanation WHERE expense_id = :p0 AND status = 'GENERATED'", expenseId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'EXPLANATION_UNAVAILABLE' "
                + "AND details_json LIKE '%ACCESS_REVOKED_DURING_GENERATION%'", expenseId)).isEqualTo(1);
    }

    @Test
    void e31RequestAuthorizationNeverReachesTheProvider() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        String post = explanations(e.expenseId(), 1);
        assertThat(fx.login(auditor).post(post, null).status()).isEqualTo(403);
        assertThat(fx.login(fx.member(tenant, AppRole.EMPLOYEE)).post(post, null).status()).isEqualTo(403);
        assertThat(fx.login(fx.member(tenant, AppRole.EMPLOYEE)).get(post).status()).isEqualTo(403);
        assertThat(fx.login(owner).get(post).status()).isEqualTo(403);
        jdbc.sql("INSERT INTO membership_role (tenant_id, membership_id, role, granted_at, granted_by_user_id) VALUES (:t, :m, 'REVIEWER', SYSUTCDATETIME(), :u)")
                .param("t", tenant.id()).param("m", owner.membershipId()).param("u", owner.userId()).update();
        Response self = fx.login(owner).post(post, null);
        assertThat(self.status()).isEqualTo(403);
        assertThat(self.code()).isEqualTo("SELF_REVIEW_FORBIDDEN");
        assertThat(fake.calls()).isZero();
        assertThat(rows(e.expenseId())).isZero();
    }
}
