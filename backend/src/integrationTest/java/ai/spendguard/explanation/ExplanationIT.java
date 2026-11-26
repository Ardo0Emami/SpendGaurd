package ai.spendguard.explanation;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.explanation.provider.FakeExplanationProvider.Mode;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Explanation API against the real database: access control, wire shape, caching, withheld/unavailable states, rate limits. */
class ExplanationIT extends ExplanationItBase {

    @Test
    void reviewerRequestsAnExplanationAndGetsServerRenderedFacts() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json("status")).isEqualTo("GENERATED");
        assertThat(r.node("current").asBoolean()).isTrue();
        assertThat(r.node("stale").asBoolean()).isFalse();
        assertThat(r.json("provider")).isEqualTo("fake");
        assertThat(r.json("label")).isEqualTo("Test provider (template output)");
        assertThat(r.json("promptVersion")).isEqualTo("expl-v2");
        assertThat(r.json("evidenceSnapshotHash")).startsWith("sha256:");
        assertThat(r.node("aiGenerated").asBoolean()).isTrue();
        assertThat(r.node("rawOutput").isNull()).isTrue();
        assertThat(r.node("findings").get(0).get("fact").asText())
                .isEqualTo("HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit of rule 'Travel / HOTEL' by CAD 330.00.");
        assertThat(r.node("findings").get(0).get("priority").asText()).isEqualTo("HIGH");
        assertThat(r.node("recommendedChecks").get(0).get("text").asText()).isNotBlank();
        assertThat(r.node("limitations").get(0).get("text").asText()).isNotBlank();
        assertThat(r.node("validationReport", "passed").asBoolean()).isTrue();
        assertThat(r.json("deterministicSummaryUrl")).endsWith("/expenses/" + e.expenseId() + "/revisions/1/evidence-summary");
        // audit: requested before the call, then generated, both with the redacted details and no text
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'EXPLANATION_REQUESTED'", e.expenseId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'EXPLANATION_GENERATED' AND details_json LIKE '%snapshotHash%'",
                e.expenseId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND details_json LIKE '%Conference%'", e.expenseId())).isZero();
    }

    @Test
    void cacheHitReturns200WithoutAProviderCall() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        Response first = reviewerClient.post(explanations(e.expenseId(), 1), null);
        Response second = reviewerClient.post(explanations(e.expenseId(), 1), "{}");
        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.json("id")).isEqualTo(first.json("id"));
        assertThat(fake.calls()).isEqualTo(1);
        assertThat(rows(e.expenseId())).isEqualTo(1);
    }

    @Test
    void unknownBodyFieldsAreRejected() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), "{\"regenerate\":true}");
        assertThat(r.status()).isEqualTo(400);
        assertThat(fake.calls()).isZero();
    }

    @Test
    void accessControlMatrix() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        String post = explanations(e.expenseId(), 1);
        ApiClient employee = fx.login(fx.member(tenant, AppRole.EMPLOYEE));
        ApiClient ownerClient = fx.login(owner);
        ApiClient auditorClient = fx.login(auditor);
        ApiClient adminClient = fx.login(admin);
        // request: REVIEWER only
        assertThat(employee.post(post, null).status()).isEqualTo(403);
        assertThat(ownerClient.post(post, null).status()).isEqualTo(403);
        assertThat(auditorClient.post(post, null).code()).isEqualTo("ACCESS_DENIED");
        assertThat(adminClient.post(post, null).code()).isEqualTo("ACCESS_DENIED");
        // own expense: a reviewer who also owns the expense
        jdbc.sql("INSERT INTO membership_role (tenant_id, membership_id, role, granted_at, granted_by_user_id) VALUES (:t, :m, 'REVIEWER', SYSUTCDATETIME(), :u)")
                .param("t", tenant.id()).param("m", owner.membershipId()).param("u", owner.userId()).update();
        Response self = ownerClient.post(post, null);
        assertThat(self.status()).isEqualTo(403);
        assertThat(self.code()).isEqualTo("SELF_REVIEW_FORBIDDEN");
        assertThat(fake.calls()).isZero();
        // read: employee never, auditor and reviewer yes
        assertThat(employee.get(post).status()).isEqualTo(403);
        assertThat(employee.get(summaryPath(e.expenseId(), 1)).status()).isEqualTo(403);
        assertThat(ownerClient.get(post).status()).isEqualTo(403); // REVIEWER and owner: still refused (HC1)
        assertThat(ownerClient.get(summaryPath(e.expenseId(), 1)).status()).isEqualTo(403);
        assertThat(adminClient.get(post).status()).isEqualTo(403);
        assertThat(auditorClient.get(post).status()).isEqualTo(200);
        assertThat(auditorClient.get(summaryPath(e.expenseId(), 1)).status()).isEqualTo(200);
        assertThat(reviewerClient.get(summaryPath(e.expenseId(), 1)).status()).isEqualTo(200);
        // not found: unknown expense, unknown revision, foreign tenant
        assertThat(reviewerClient.post(explanations(UUID.randomUUID(), 1), null).status()).isEqualTo(404);
        assertThat(reviewerClient.post(explanations(e.expenseId(), 7), null).status()).isEqualTo(404);
        var other = fx.tenant();
        ApiClient foreign = fx.login(fx.member(other, AppRole.REVIEWER));
        assertThat(foreign.post(fx.path(other, "/expenses/" + e.expenseId() + "/revisions/1/explanations"), null).status()).isEqualTo(404);
        assertThat(foreign.get(fx.path(other, "/expenses/" + e.expenseId() + "/revisions/1/evidence-summary")).status()).isEqualTo(404);
        // anonymous
        assertThat(anonymous().post(post, null).status()).isIn(401, 403);
        assertThat(fake.calls()).isZero();
    }

    @Test
    void rawOutputIsVisibleOnlyToTheAuditor() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setMode(Mode.LOW_PRIORITY_VIOLATION);
        Response w = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(w.status()).isEqualTo(201);
        assertThat(w.json("status")).isEqualTo("WITHHELD");
        assertThat(w.node("reasons").toString()).isEqualTo("[\"PRIORITY_BELOW_FLOOR\"]");
        assertThat(w.node("summary").isNull()).isTrue();
        assertThat(w.node("findings").isNull()).isTrue();
        assertThat(w.node("rawOutput").isNull()).isTrue();
        assertThat(w.node("current").asBoolean()).isFalse();
        assertThat(w.node("validationReport", "passed").asBoolean()).isFalse();
        assertThat(w.node("validationReport", "checks").toString()).contains("\"G4\"");
        // the deterministic summary is still available, a WITHHELD row is not cached and can be retried
        assertThat(reviewerClient.get(summaryPath(e.expenseId(), 1)).status()).isEqualTo(200);
        fake.setMode(Mode.NONE);
        Response retry = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.json("status")).isEqualTo("GENERATED");
        assertThat(fake.calls()).isEqualTo(2);
        String withheldId = w.json("id");
        Response asReviewer = reviewerClient.get(fx.path(tenant, "/explanations/" + withheldId));
        assertThat(asReviewer.node("rawOutput").isNull()).isTrue();
        Response asAuditor = fx.login(auditor).get(fx.path(tenant, "/explanations/" + withheldId));
        assertThat(asAuditor.status()).isEqualTo(200);
        assertThat(asAuditor.node("rawOutput", "findings").isArray()).isTrue();
        // newest first, all rows listed
        Response list = reviewerClient.get(explanations(e.expenseId(), 1));
        assertThat(list.node("items")).hasSize(2);
        assertThat(list.node("items").get(0).get("status").asText()).isEqualTo("GENERATED");
    }

    @Test
    void providerFailuresAreResourceStatesNotHttpErrors() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        for (var c : new Object[][] {{Mode.TIMEOUT, "PROVIDER_TIMEOUT"}, {Mode.RATE_LIMITED, "PROVIDER_RATE_LIMITED"}, {Mode.UNAVAILABLE_5XX, "PROVIDER_ERROR"}}) {
            fake.setMode((Mode) c[0]);
            Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
            assertThat(r.status()).isEqualTo(201);
            assertThat(r.json("status")).isEqualTo("UNAVAILABLE");
            assertThat(r.node("reasons").toString()).isEqualTo("[\"" + c[1] + "\"]");
            assertThat(r.node("summary").isNull()).isTrue();
            assertThat(reviewerClient.get(summaryPath(e.expenseId(), 1)).status()).isEqualTo(200);
        }
        assertThat(count("SELECT COUNT(*) FROM explanation WHERE expense_id = :p0 AND status = 'GENERATED'", e.expenseId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'EXPLANATION_UNAVAILABLE'", e.expenseId())).isEqualTo(3);
    }

    @Test
    void evidenceSummaryIsTheDeterministicFacts() {
        var e = seed.expense(tenant, owner, "680.00", "ELEVATED", true);
        Response r = reviewerClient.get(summaryPath(e.expenseId(), 1));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.node("items").get(0).get("evidenceRef").asText()).isEqualTo("POL-1");
        assertThat(r.node("items").get(0).get("fact").asText())
                .isEqualTo("HOTEL expense of CAD 680.00 exceeds the CAD 350.00 limit of rule 'Travel / HOTEL' by CAD 330.00.");
        assertThat(r.raw()).contains("A possible duplicate was found").contains("rates the risk as ELEVATED");
        assertThat(fake.calls()).isZero();
    }

    @Test
    void perUserRateLimitStopsBeforeAnyProviderCallAndIsAudited() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        fake.setMode(Mode.TIMEOUT); // UNAVAILABLE is never cached, so every request needs the limiter
        for (int i = 0; i < 5; i++) {
            assertThat(reviewerClient.post(explanations(e.expenseId(), 1), null).status()).isEqualTo(201);
        }
        Response limited = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.code()).isEqualTo("EXPLANATION_RATE_LIMITED");
        assertThat(limited.header("Retry-After")).isNotNull();
        assertThat(fake.calls()).isEqualTo(5);
        assertThat(rows(e.expenseId())).isEqualTo(5); // nothing attempted, no row for the denial
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'EXPLANATION_REQUEST_DENIED' AND outcome = 'DENIED'",
                e.expenseId())).isEqualTo(1);
    }

    @Test
    void dailyTokenBudgetIsEnforcedFromStoredTokens() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        UUID row = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO explanation (id, tenant_id, expense_id, revision_id, revision_no, status, evidence_snapshot_json, evidence_snapshot_hash,
                    prompt_version, template_version, prompt_sha256, provider, error_code, input_tokens, output_tokens, requested_by_membership_id, created_at)
                VALUES (:id, :t, :e, :r, 1, 'UNAVAILABLE', '{}', :h, 'expl-v2', 'fact-templates-v1', :h, 'fake', 'PROVIDER_ERROR', 190000, 20000, :m, SYSUTCDATETIME())
                """).param("id", row).param("t", tenant.id()).param("e", e.expenseId()).param("r", e.revision1()).param("h", "a".repeat(64))
                .param("m", reviewer.membershipId()).update();
        Response r = reviewerClient.post(explanations(e.expenseId(), 1), null);
        assertThat(r.status()).isEqualTo(429);
        assertThat(r.code()).isEqualTo("EXPLANATION_BUDGET_EXCEEDED");
        assertThat(fake.calls()).isZero();
    }

    @Test
    void explanationRowsAreInsertOnly() {
        var e = seed.expense(tenant, owner, "680.00", "LOW");
        reviewerClient.post(explanations(e.expenseId(), 1), null);
        var ex = org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> jdbc.sql("UPDATE explanation SET status = 'WITHHELD' WHERE expense_id = :e").param("e", e.expenseId()).update());
        assertThat(ex.getMessage()).containsIgnoringCase("denied");
    }
}
