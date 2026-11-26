package ai.spendguard.assessment;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.shared.security.AppRole;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Retry / reassessment endpoints: the full D14 state x action matrix, permissions, idempotency, AC-08.5 and AC-08.6. */
class MlRetryReassessIT extends MlIntegrationTest {

    private record S(World w, Exp e, UUID mlId) {}

    private S seeded(String status, String error) {
        World w = world();
        if ("NO_ACTIVE_MODEL".equals(error)) {
            noActiveModel();
        } else {
            activeModel();
        }
        Exp e = expense(w.tenant(), w.employee().membershipId(), "m", "100.00", LocalDate.of(2026, 10, 13), LocalDateTime.of(2026, 10, 14, 1, 0));
        UUID id = schedule(w.tenant(), e);
        if (status != null) {
            setState(id, status, error);
        }
        return new S(w, e, id);
    }

    private Response retry(S s) {
        return postIdem(s.w().reviewerClient(), mlPath(s.w().tenant(), s.e(), "/" + s.mlId() + "/retry"), null, key());
    }

    private Response reassess(S s, String body) {
        return postIdem(s.w().reviewerClient(), mlPath(s.w().tenant(), s.e(), "/reassessments"), body, key());
    }

    @Test
    void matrixPending() {
        S a = seeded(null, null);
        assertThat(retry(a).code()).isEqualTo("ML_ASSESSMENT_IN_PROGRESS");
        assertThat(reassess(a, null).code()).isEqualTo("ML_ASSESSMENT_IN_PROGRESS");
    }

    @Test
    void matrixSucceeded() {
        S a = seeded("SUCCEEDED", null);
        assertThat(retry(a).code()).isEqualTo("ML_ASSESSMENT_NOT_RETRYABLE");
        assertThat(reassess(seeded("SUCCEEDED", null), null).status()).isEqualTo(201);
    }

    @Test
    void matrixFailedAndRetryableUnavailable() {
        for (String[] c : new String[][]{{"FAILED", "INVALID_BUNDLE"}, {"UNAVAILABLE", "TIMEOUT"}, {"UNAVAILABLE", "MODEL_NOT_FOUND"},
                {"UNAVAILABLE", "WORKER_ABANDONED"}}) {
            S a = seeded(c[0], c[1]);
            Response r = retry(a);
            assertThat(r.status()).as("retry %s/%s", c[0], c[1]).isEqualTo(200);
            assertThat(r.json("id")).isEqualTo(a.mlId().toString());
            assertThat(r.json("status")).isEqualTo("PENDING");
            assertThat(r.json("generation")).isEqualTo("1");
            assertThat(reassess(seeded(c[0], c[1]), null).status()).as("reassess %s/%s", c[0], c[1]).isEqualTo(201);
        }
    }

    @Test
    void matrixInsufficientHistory() {
        S a = seeded("UNAVAILABLE", "INSUFFICIENT_HISTORY");
        assertThat(retry(a).code()).isEqualTo("ML_ASSESSMENT_NOT_RETRYABLE");
        assertThat(reassess(seeded("UNAVAILABLE", "INSUFFICIENT_HISTORY"), null).status()).isEqualTo(201);
    }

    @Test
    void matrixNoActiveModelPinsOrConflicts() {
        S a = seeded("UNAVAILABLE", "NO_ACTIVE_MODEL"); // submitted with no model... then none exists
        noActiveModel();
        assertThat(retry(a).code()).isEqualTo("NO_ACTIVE_MODEL");
        assertThat(reassess(a, null).code()).isEqualTo("NO_ACTIVE_MODEL");
        assertThat(status(a.mlId())).as("conflicts change nothing").isEqualTo("UNAVAILABLE");

        UUID model = activeModel();
        Response r = retry(a);
        assertThat(r.status()).isEqualTo(200);
        assertThat(ml(a.mlId()).get("model_version_id").toString()).isEqualToIgnoringCase(model.toString());
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND idempotency_key = ?", a.mlId(), "ML_SCORE:" + a.mlId() + ":1")).isEqualTo(1);

        S b = seeded("UNAVAILABLE", "NO_ACTIVE_MODEL");
        activeModel();
        assertThat(reassess(b, null).status()).isEqualTo(201);
    }

    @Test
    void permissionsSelfReviewAndIdempotencyKeyRules() {
        S a = seeded("FAILED", "INVALID_BUNDLE");
        ApiClient employee = fx.login(a.w().employee());
        assertThat(postIdem(employee, mlPath(a.w().tenant(), a.e(), "/" + a.mlId() + "/retry"), null, key()).status()).isEqualTo(403);
        var admin = fx.login(fx.member(a.w().tenant(), AppRole.TENANT_ADMIN));
        assertThat(postIdem(admin, mlPath(a.w().tenant(), a.e(), "/reassessments"), null, key()).code()).isEqualTo("ACCESS_DENIED");

        // a reviewer's own expense: SELF_REVIEW_FORBIDDEN even with the REVIEWER role
        Exp own = expense(a.w().tenant(), a.w().reviewer().membershipId(), "own", "10.00", LocalDate.of(2026, 10, 13), LocalDateTime.of(2026, 10, 14, 2, 0));
        UUID ownMl = schedule(a.w().tenant(), own);
        setState(ownMl, "FAILED", "INVALID_BUNDLE");
        assertThat(postIdem(a.w().reviewerClient(), mlPath(a.w().tenant(), own, "/" + ownMl + "/retry"), null, key()).code()).isEqualTo("SELF_REVIEW_FORBIDDEN");
        assertThat(postIdem(a.w().reviewerClient(), mlPath(a.w().tenant(), own, "/reassessments"), null, key()).code()).isEqualTo("SELF_REVIEW_FORBIDDEN");
        assertThat(status(ownMl)).isEqualTo("FAILED");

        assertThat(postIdem(a.w().reviewerClient(), mlPath(a.w().tenant(), a.e(), "/" + a.mlId() + "/retry"), null, null).code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(postIdem(a.w().reviewerClient(), mlPath(a.w().tenant(), a.e(), "/" + a.mlId() + "/retry"), null, "short").code()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
        assertThat(status(a.mlId())).isEqualTo("FAILED");
    }

    @Test
    void foreignTenantReviewerSeesNotFound() {
        S a = seeded("FAILED", "INVALID_BUNDLE");
        World other = world();
        assertThat(postIdem(other.reviewerClient(), fx.path(other.tenant(), "/expenses/" + a.e().expenseId() + "/revisions/1/assessments/ml/" + a.mlId() + "/retry"), null, key()).status()).isEqualTo(404);
    }

    @Test
    void idempotentReplayAndKeyReuse() {
        S a = seeded("FAILED", "INVALID_BUNDLE");
        String k = key();
        String path = mlPath(a.w().tenant(), a.e(), "/" + a.mlId() + "/retry");
        Response first = postIdem(a.w().reviewerClient(), path, null, k);
        assertThat(first.status()).isEqualTo(200);
        Response replay = postIdem(a.w().reviewerClient(), path, null, k);
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.header("Idempotent-Replayed")).isEqualTo("true");
        assertThat(replay.raw()).isEqualTo(first.raw());
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ?", a.mlId())).as("no second side effect").isEqualTo(2);
        // same key and operation, different request (the same key under another operation is another scope)
        Response reuse = postIdem(a.w().reviewerClient(), mlPath(a.w().tenant(), a.e(), "/" + UUID.randomUUID() + "/retry"), null, k);
        assertThat(reuse.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(reuse.status()).isEqualTo(422);
        // a different key on the already-applied command is not a replay: the guard answers
        assertThat(postIdem(a.w().reviewerClient(), path, null, key()).code()).isEqualTo("ML_ASSESSMENT_IN_PROGRESS");
    }

    @Test
    void retryRecoversWithoutSecondActiveRow() { // AC-08.5
        S a = seeded(null, null);
        STUB.reset(r -> MlStub.problem(404, "MODEL_NOT_FOUND"));
        worker.pollAndWait();
        assertThat(status(a.mlId())).isEqualTo("UNAVAILABLE");
        STUB.reset(r -> MlStub.success(r, 0.3, 0.9));
        assertThat(retry(a).status()).isEqualTo(200);
        worker.pollAndWait();
        assertThat(status(a.mlId())).isEqualTo("SUCCEEDED");
        assertThat(count("SELECT COUNT(*) FROM ml_assessment WHERE revision_id = ? AND is_active = 1", a.e().revisionId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ml_assessment WHERE revision_id = ?", a.e().revisionId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ?", a.mlId())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = ? AND action = 'ML_RETRY_REQUESTED'", a.mlId())).isEqualTo(1);
    }

    @Test
    void reassessmentCreatesNewRowAndSupersedesOldOne() { // AC-08.6
        S a = seeded(null, null);
        STUB.reset(r -> MlStub.success(r, 0.95, 0.9));
        worker.pollAndWait();
        var before = ml(a.mlId());
        UUID second = activeModel(); // a new ACTIVE model
        Response r = reassess(a, null);
        assertThat(r.status()).isEqualTo(201);
        UUID newId = UUID.fromString(r.json("id"));
        assertThat(newId).isNotEqualTo(a.mlId());
        assertThat(r.json("status")).isEqualTo("PENDING");
        assertThat(r.json("isActive")).isEqualTo("true");
        var old = ml(a.mlId());
        assertThat(old.get("is_active")).isEqualTo(false);
        assertThat(old.get("superseded_by").toString()).isEqualToIgnoringCase(newId.toString());
        assertThat(old.get("score")).isEqualTo(before.get("score"));
        assertThat(old.get("status")).isEqualTo("SUCCEEDED");
        assertThat(old.get("model_version_id")).isEqualTo(before.get("model_version_id"));
        assertThat(ml(newId).get("model_version_id").toString()).isEqualToIgnoringCase(second.toString());
        assertThat(count("SELECT COUNT(*) FROM ml_assessment WHERE revision_id = ? AND is_active = 1", a.e().revisionId())).isEqualTo(1);
        STUB.reset(rq -> MlStub.success(rq, 0.1, 0.9));
        worker.pollAndWait();
        assertThat(status(newId)).isEqualTo("SUCCEEDED");
        var list = a.w().reviewerClient().get(mlPath(a.w().tenant(), a.e(), "?includeAttempts=true"));
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.node().size()).isEqualTo(2);
        assertThat(list.node().get(0).get("isActive").asBoolean()).isTrue();
        assertThat(list.node().get(0).get("attempts").size()).isEqualTo(1);
    }

    @Test
    void reassessTargetsRegisteredVerifiedModelOnly() {
        S a = seeded("FAILED", "INVALID_BUNDLE");
        UUID registered = model("hgb-2026.12.1", 0.9, null, false);
        STUB.reset(r -> MlStub.problem(409, "MODEL_HASH_MISMATCH")); // verify fails
        assertThat(reassess(a, "{\"modelVersionId\":\"" + registered + "\"}").code()).isEqualTo("MODEL_VERIFICATION_FAILED");
        assertThat(count("SELECT COUNT(*) FROM ml_assessment WHERE revision_id = ?", a.e().revisionId())).isEqualTo(1);
        STUB.reset(r -> MlStub.Resp.json(200, "{\"status\":\"OK\"}"));
        Response ok = reassess(a, "{\"modelVersionId\":\"" + registered + "\"}");
        assertThat(ok.status()).isEqualTo(201);
        assertThat(ml(UUID.fromString(ok.json("id"))).get("model_version_id").toString()).isEqualToIgnoringCase(registered.toString());
        // the registered model stays REGISTERED (reassessment does not activate it)
        assertThat(registry.byId(registered).orElseThrow().status()).isEqualTo("REGISTERED");

        S b = seeded("FAILED", "INVALID_BUNDLE");
        UUID retired = model("hgb-2026.12.2", 0.9, null, false);
        jdbc.sql("UPDATE model_version SET status = 'RETIRED' WHERE id = :id").param("id", retired).update();
        assertThat(reassess(b, "{\"modelVersionId\":\"" + retired + "\"}").code()).isEqualTo("MODEL_NOT_ACTIVATABLE");
        assertThat(reassess(b, "{\"modelVersionId\":\"" + UUID.randomUUID() + "\"}").code()).isEqualTo("MODEL_NOT_ACTIVATABLE");
    }

    @Test
    void concurrentRetryAndReassessExactlyOneSucceeds() throws Exception {
        for (int round = 0; round < 5; round++) {
            S a = seeded("FAILED", "INVALID_BUNDLE");
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Response>> fs = new ArrayList<>();
            fs.add(pool.submit(() -> {
                go.await();
                return retry(a);
            }));
            fs.add(pool.submit(() -> {
                go.await();
                return reassess(a, null);
            }));
            go.countDown();
            List<Response> rs = new ArrayList<>();
            for (Future<Response> f : fs) {
                rs.add(f.get());
            }
            pool.shutdown();
            long ok = rs.stream().filter(r -> r.status() == 200 || r.status() == 201).count();
            assertThat(ok).as("round %d: %s", round, rs.stream().map(Response::raw).toList()).isEqualTo(1);
            assertThat(rs.stream().filter(r -> r.status() == 409).map(Response::code)).containsExactly("ML_ASSESSMENT_IN_PROGRESS");
            assertThat(count("SELECT COUNT(*) FROM ml_assessment WHERE revision_id = ? AND is_active = 1", a.e().revisionId())).isEqualTo(1);
        }
    }

    @Test
    void concurrentIdenticalKeyAppliesOnce() throws Exception {
        S a = seeded("FAILED", "INVALID_BUNDLE");
        String k = key();
        String path = mlPath(a.w().tenant(), a.e(), "/" + a.mlId() + "/retry");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Response>> fs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                return postIdem(a.w().reviewerClient(), path, null, k);
            }));
        }
        go.countDown();
        for (Future<Response> f : fs) {
            assertThat(f.get().status()).isEqualTo(200);
        }
        pool.shutdown();
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ?", a.mlId())).isEqualTo(2);
        assertThat(ml(a.mlId()).get("generation")).isEqualTo(1);
    }
}
