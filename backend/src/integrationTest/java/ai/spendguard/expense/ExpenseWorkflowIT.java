package ai.spendguard.expense;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import ai.spendguard.support.WorkflowFx;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** AC-04.1-04.5 plus visibility (cross-tenant 404, employee isolation, drafts private): create/edit/list/detail/submit over HTTP. */
class ExpenseWorkflowIT extends ApiIntegrationTest {

    TenantFx t;
    UserFx admin;
    UserFx emp;
    ApiClient empC;
    WorkflowFx wf;

    @BeforeEach
    void setup() {
        t = fx.tenant();
        admin = fx.member(t, AppRole.TENANT_ADMIN);
        emp = fx.member(t, AppRole.EMPLOYEE);
        empC = fx.login(emp);
        wf = new WorkflowFx(jdbc, fx);
        wf.simplePolicy(t, admin.userId(), WorkflowFx.hotel("350.00"));
    }

    private LocalDate day() {
        return WorkflowFx.today().minusDays(2);
    }

    private List<String> errorFields(Response r) {
        List<String> out = new ArrayList<>();
        r.node("errors").forEach(n -> out.add(n.get("field").asText() + ":" + n.get("code").asText()));
        return out;
    }

    private int count(String table, String expenseId) {
        return jdbc.sql("SELECT COUNT(*) FROM " + table + " WHERE expense_id = :e").param("e", UUID.fromString(expenseId)).query(Integer.class).single();
    }

    @Test
    void ac041_createdDraftHasRevisionOneAndIsPrivateToTheOwner() {
        JsonNode e = wf.create(empC, t, wf.body("  Fairmont  Royal York ", "680.00", day()));
        assertThat(e.get("status").asText()).isEqualTo("DRAFT");
        assertThat(e.get("currentRevisionNo").asInt()).isEqualTo(1);
        assertThat(e.get("currentRevision").get("state").asText()).isEqualTo("DRAFT");
        assertThat(e.get("currentRevision").get("merchant").asText()).isEqualTo("  Fairmont  Royal York ");
        assertThat(e.get("currentRevision").get("merchantNormalized").asText()).isEqualTo("fairmont royal york");
        assertThat(e.get("currentRevision").get("amount").get("amount").asText()).isEqualTo("680.00");
        String id = e.get("id").asText();
        ApiClient other = fx.login(fx.member(t, AppRole.EMPLOYEE));
        assertThat(other.get(fx.path(t, "/expenses/" + id)).status()).isEqualTo(404);
        assertThat(other.get(fx.path(t, "/expenses/" + id + "/revisions")).status()).isEqualTo(404);
        ApiClient reviewer = fx.login(fx.member(t, AppRole.REVIEWER));
        assertThat(reviewer.get(fx.path(t, "/expenses/" + id)).status()).isEqualTo(404); // drafts are private (HC6)
        assertThat(reviewer.get(fx.path(t, "/expenses?scope=all")).node("items")).isEmpty();
        assertThat(other.get(fx.path(t, "/expenses?scope=all")).status()).isEqualTo(403);
        assertThat(other.get(fx.path(t, "/expenses")).node("items")).isEmpty();
        // cross-tenant: the same id under another tenant is not found, and the foreign tenant path is not even visible
        TenantFx t2 = fx.tenant();
        ApiClient foreign = fx.login(fx.member(t2, AppRole.EMPLOYEE));
        assertThat(foreign.get(fx.path(t2, "/expenses/" + id)).status()).isEqualTo(404);
        assertThat(foreign.get(fx.path(t, "/expenses/" + id)).status()).isEqualTo(404);
        // server-owned fields are rejected
        Map<String, Object> mass = wf.body("X", "1.00", day());
        mass.put("status", "APPROVED");
        assertThat(empC.post(fx.path(t, "/expenses"), mass).code()).isEqualTo("MALFORMED_REQUEST");
        // only employees create
        assertThat(reviewer.post(fx.path(t, "/expenses"), wf.body("X", "1.00", day())).status()).isEqualTo(403);
    }

    @Test
    void ac042_invalidInputsAreRejectedWithFieldErrors() {
        assertThat(errorFields(empC.post(fx.path(t, "/expenses"), wf.body("X", "0.00", day())))).contains("amount.amount:NOT_POSITIVE");
        assertThat(errorFields(empC.post(fx.path(t, "/expenses"), wf.body("X", "-5.00", day())))).contains("amount.amount:NOT_POSITIVE");
        assertThat(errorFields(empC.post(fx.path(t, "/expenses"), wf.body("X", "350.001", day())))).contains("amount.amount:INVALID_SCALE");
        assertThat(errorFields(empC.post(fx.path(t, "/expenses"), wf.body("X", "10.5", "JPY", day())))).contains("amount.amount:INVALID_SCALE");
        assertThat(errorFields(empC.post(fx.path(t, "/expenses"), wf.body("X", "10.00", "XXX", day())))).contains("amount.currency:UNSUPPORTED_CURRENCY");
        Map<String, Object> badCountry = wf.body("X", "10.00", day());
        badCountry.put("country", "ZZ");
        badCountry.put("category", "NOPE");
        badCountry.put("transactionDate", "2026-02-30");
        assertThat(errorFields(empC.post(fx.path(t, "/expenses"), badCountry))).contains("country:UNKNOWN_REFERENCE", "category:UNKNOWN_REFERENCE",
                "transactionDate:INVALID_DATE");
        assertThat(wf.create(empC, t, wf.body("Yen", "1000", "JPY", day())).get("currentRevision").get("amount").get("amount").asText()).isEqualTo("1000");
    }

    @Test
    void ac042_submitValidationFailureIsAtomicNothingPersisted() {
        // a draft with a future date and a missing description saves (lenient) but cannot be submitted
        Map<String, Object> body = wf.body("Future Inn", "50.00", WorkflowFx.today().plusDays(1));
        body.remove("description");
        JsonNode e = wf.create(empC, t, body);
        String id = e.get("id").asText();
        String key = WorkflowFx.key();
        Response r = wf.submit(empC, t, e, key);
        assertThat(r.status()).as(r.raw()).isEqualTo(422);
        assertThat(errorFields(r)).contains("transactionDate:DATE_IN_FUTURE", "description:REQUIRED");
        assertThat(wf.get(empC, t, id).json("status")).isEqualTo("DRAFT");
        assertThat(wf.get(empC, t, id).json("version")).isEqualTo(e.get("version").asText());
        assertThat(count("expense_revision", id)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM expense_revision WHERE expense_id = :e AND submitted_at IS NOT NULL").param("e", UUID.fromString(id)).query(Integer.class).single()).isZero();
        assertThat(count("policy_assessment", id) + count("duplicate_assessment", id) + count("ml_assessment", id)).isZero();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM idempotency_record WHERE tenant_id = :t AND idempotency_key = :k").param("t", t.id()).param("k", key).query(Integer.class).single()).isZero();
        assertThat(count("audit_event", id)).isEqualTo(1); // EXPENSE_CREATED only
        // the retry with the same key re-executes after the draft was fixed; today's date is accepted
        body.put("transactionDate", WorkflowFx.today().toString());
        body.put("description", "fixed");
        Response saved = empC.put(fx.path(t, "/expenses/" + id), withVersion(body, e.get("version").asText()));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        Response ok = wf.submit(empC, t, id, saved.json("version"), key, null);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        assertThat(ok.json("expense", "status")).isEqualTo("SUBMITTED");
    }

    private static Map<String, Object> withVersion(Map<String, Object> body, String version) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(body);
        m.put("expectedVersion", version);
        return m;
    }

    @Test
    void ac043_idempotentRetrySameKeyReplaysWithoutASecondEffect() {
        JsonNode e = wf.create(empC, t, wf.body("Hilton", "120.00", day()));
        String id = e.get("id").asText();
        String key = WorkflowFx.key();
        Response first = wf.submit(empC, t, e, key);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        assertThat(first.header("Idempotent-Replayed")).isNull();
        assertThat(first.json("expense", "status")).isEqualTo("SUBMITTED");
        assertThat(first.node("assessments", "ml", "status").asText()).isEqualTo("PENDING");
        Response replay = wf.submit(empC, t, e, key);
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(replay.json()).isEqualTo(first.json());
        assertThat(count("expense_revision", id)).isEqualTo(1);
        assertThat(count("policy_assessment", id)).isEqualTo(1);
        assertThat(count("ml_assessment", id)).isEqualTo(1);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_event WHERE expense_id = :e AND action = 'EXPENSE_SUBMITTED'").param("e", UUID.fromString(id)).query(Integer.class).single()).isEqualTo(1);
        // a different key on the already applied command is not a replay: the normal guards reject it
        Response other = wf.submit(empC, t, e, WorkflowFx.key());
        assertThat(other.status()).isEqualTo(409);
        assertThat(other.code()).isIn("STALE_VERSION", "INVALID_STATE_TRANSITION");
        assertThat(count("expense_revision", id)).isEqualTo(1);
        // the same key for another resource: payload differs -> 422
        JsonNode e2 = wf.create(empC, t, wf.body("Other", "10.00", day()));
        assertThat(wf.submit(empC, t, e2, key).code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        // header rules
        assertThat(empC.post(fx.path(t, "/expenses/" + e2.get("id").asText() + "/submit"), Map.of("expectedVersion", e2.get("version").asText())).code())
                .isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(wf.submit(empC, t, e2, "short").code()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
    }

    @Test
    void ac043_replayIsReauthorizedAndConcurrentSameKeyYieldsOneRevision() throws Exception {
        JsonNode e = wf.create(empC, t, wf.body("Hilton", "120.00", day()));
        String id = e.get("id").asText();
        String key = WorkflowFx.key();
        ApiClient second = fx.login(emp);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Response> a = pool.submit(() -> { go.await(); return wf.submit(empC, t, e, key); });
        Future<Response> b = pool.submit(() -> { go.await(); return wf.submit(second, t, e, key); });
        go.countDown();
        Response ra = a.get();
        Response rb = b.get();
        pool.shutdown();
        assertThat(ra.status()).as(ra.raw()).isEqualTo(200);
        assertThat(rb.status()).as(rb.raw()).isEqualTo(200);
        assertThat(List.of(String.valueOf(ra.header("Idempotent-Replayed")), String.valueOf(rb.header("Idempotent-Replayed")))).containsExactlyInAnyOrder("true", "null");
        assertThat(ra.json()).isEqualTo(rb.json());
        assertThat(jdbc.sql("SELECT COUNT(*) FROM expense_revision WHERE expense_id = :e AND submitted_at IS NOT NULL").param("e", UUID.fromString(id)).query(Integer.class).single()).isEqualTo(1);
        assertThat(count("ml_assessment", id)).isEqualTo(1);
        // access revoked: the replay never bypasses it
        jdbc.sql("UPDATE membership SET status = 'DEACTIVATED', deactivated_at = SYSUTCDATETIME() WHERE id = :m").param("m", emp.membershipId()).update();
        assertThat(wf.submit(empC, t, e, key).status()).isIn(403, 404);
    }

    @Test
    void ac043_optionalIdempotencyOnCreateReplaysTheSameExpense() {
        String key = WorkflowFx.key();
        Map<String, Object> body = wf.body("Once", "10.00", day());
        Response a = empC.postWithHeaders(fx.path(t, "/expenses"), body, Map.of("Idempotency-Key", key));
        Response b = empC.postWithHeaders(fx.path(t, "/expenses"), body, Map.of("Idempotency-Key", key));
        assertThat(a.status()).isEqualTo(201);
        assertThat(b.status()).isEqualTo(201);
        assertThat(b.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(b.json("id")).isEqualTo(a.json("id"));
        assertThat(a.header("Location")).endsWith(a.json("id"));
        assertThat(jdbc.sql("SELECT COUNT(*) FROM expense WHERE tenant_id = :t").param("t", t.id()).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void ac044_ac045_submittedAndFinalizedExpensesCannotBeEditedOrSubmittedAgain() {
        JsonNode s = wf.createAndSubmit(empC, t, wf.body("Hilton", "120.00", day()));
        String id = s.get("expense").get("id").asText();
        String version = s.get("expense").get("version").asText();
        Response edit = empC.put(fx.path(t, "/expenses/" + id), withVersion(wf.body("Hilton", "1.00", day()), version));
        assertThat(edit.status()).isEqualTo(409);
        assertThat(edit.code()).isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(wf.submit(empC, t, id, version, WorkflowFx.key(), null).code()).isEqualTo("INVALID_STATE_TRANSITION");
        // finalize it through the review API (every acknowledgement given)
        UserFx reviewer = fx.member(t, AppRole.REVIEWER);
        ApiClient rc = fx.login(reviewer);
        String token = wf.token(rc, t, id, 1);
        Response d = rc.post(fx.path(t, "/expenses/" + id + "/decisions"),
                wf.decision("APPROVE", 1, version, token, "ok", "POLICY_VIOLATION", "ASSESSMENT_INCOMPLETE", "POSSIBLE_DUPLICATE", "ELEVATED_ML_RISK", "ASSESSMENT_UNAVAILABLE"));
        assertThat(d.status()).as(d.raw()).isEqualTo(201);
        String finalVersion = d.json("expense", "version");
        assertThat(empC.put(fx.path(t, "/expenses/" + id), withVersion(wf.body("Hilton", "1.00", day()), finalVersion)).code()).isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(wf.submit(empC, t, id, finalVersion, WorkflowFx.key(), null).code()).isEqualTo("INVALID_STATE_TRANSITION");
        // the frozen revision is also immutable at the database
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> jdbc.sql("UPDATE expense_revision SET merchant = 'tampered' WHERE expense_id = :e").param("e", UUID.fromString(id)).update())).isNotNull();
    }

    @Test
    void draftEditsRequireTheCurrentVersionAndListFiltersWork() {
        JsonNode a = wf.create(empC, t, wf.body("Alpha", "10.00", day()));
        Response upd = empC.put(fx.path(t, "/expenses/" + a.get("id").asText()), withVersion(wf.body("Alpha 2", "11.00", day()), a.get("version").asText()));
        assertThat(upd.status()).as(upd.raw()).isEqualTo(200);
        assertThat(upd.json("version")).isNotEqualTo(a.get("version").asText());
        assertThat(upd.node("currentRevision", "merchant").asText()).isEqualTo("Alpha 2");
        Response stale = empC.put(fx.path(t, "/expenses/" + a.get("id").asText()), withVersion(wf.body("Alpha 3", "12.00", day()), a.get("version").asText()));
        assertThat(stale.code()).isEqualTo("STALE_VERSION");
        assertThat(stale.json("currentVersion")).isEqualTo(upd.json("version"));
        wf.category(t, "MEALS");
        Map<String, Object> meals = wf.body("Beta", "5.00", WorkflowFx.today().minusDays(30));
        meals.put("category", "MEALS");
        JsonNode b = wf.create(empC, t, meals);
        wf.submit(empC, t, b, WorkflowFx.key());
        assertThat(empC.get(fx.path(t, "/expenses")).node("totalItems").asInt()).isEqualTo(2);
        assertThat(empC.get(fx.path(t, "/expenses?status=SUBMITTED")).node("items")).hasSize(1);
        assertThat(empC.get(fx.path(t, "/expenses?category=MEALS")).node("items")).hasSize(1);
        assertThat(empC.get(fx.path(t, "/expenses?transactionDateFrom=" + WorkflowFx.today().minusDays(5))).node("items")).hasSize(1);
        assertThat(empC.get(fx.path(t, "/expenses?transactionDateTo=" + WorkflowFx.today().minusDays(10))).node("items")).hasSize(1);
        assertThat(empC.get(fx.path(t, "/expenses?sort=amount,asc")).node("items").get(0).get("merchant").asText()).isEqualTo("Beta");
        assertThat(empC.get(fx.path(t, "/expenses?sort=hacker")).code()).isEqualTo("INVALID_SORT");
        assertThat(empC.get(fx.path(t, "/expenses?bogus=1")).code()).isEqualTo("UNKNOWN_PARAMETER");
        assertThat(empC.get(fx.path(t, "/expenses?size=500")).node("size").asInt()).isEqualTo(100);
    }
}
