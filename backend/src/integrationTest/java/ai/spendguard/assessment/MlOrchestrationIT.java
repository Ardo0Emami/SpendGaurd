package ai.spendguard.assessment;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.assessment.MlStub.Resp;
import ai.spendguard.support.ApiClient;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Scheduler, worker, client error mapping (08 5.3.1), reaper, suspension (D15) against real SQL Server and an ML stub. */
class MlOrchestrationIT extends MlIntegrationTest {

    @Autowired DataSource dataSource;

    private record Setup(World w, Exp e, UUID mlId, UUID modelId) {}

    private Setup setup() {
        World w = world();
        UUID model = activeModel();
        Exp e = expense(w.tenant(), w.employee().membershipId(), "aurora hotel", "680.00", LocalDate.of(2026, 10, 13),
                LocalDateTime.of(2026, 10, 14, 15, 3, 22));
        return new Setup(w, e, schedule(w.tenant(), e), model);
    }

    @Test
    void schedulerPinsActiveModelAndCreatesTask() {
        Setup s = setup();
        assertThat(ml(s.mlId()).get("model_version_id").toString()).isEqualToIgnoringCase(s.modelId().toString());
        assertThat(status(s.mlId())).isEqualTo("PENDING");
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'PENDING' AND idempotency_key = ?",
                s.mlId(), "ML_SCORE:" + s.mlId() + ":0")).isEqualTo(1);
    }

    @Test
    void noActiveModelIsUnavailableWithNullModelAndNoTask() {
        World w = world();
        noActiveModel();
        Exp e = expense(w.tenant(), w.employee().membershipId(), "m", "10.00", LocalDate.of(2026, 10, 13), LocalDateTime.of(2026, 10, 14, 1, 0));
        UUID id = schedule(w.tenant(), e);
        assertThat(status(id)).isEqualTo("UNAVAILABLE");
        assertThat(ml(id).get("error_code")).isEqualTo("NO_ACTIVE_MODEL");
        assertThat(ml(id).get("model_version_id")).isNull();
        assertNoScore(id);
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ?", id)).isZero();
    }

    @Test
    void successIsRecordedWithAttemptTaskAndAudit() {
        Setup s = setup();
        STUB.reset(r -> MlStub.success(r, 0.95, 0.9));
        assertThat(worker.pollAndWait()).isGreaterThanOrEqualTo(1);
        var row = ml(s.mlId());
        assertThat(row.get("status")).isEqualTo("SUCCEEDED");
        assertThat(((java.math.BigDecimal) row.get("score")).doubleValue()).isEqualTo(0.95);
        assertThat(row.get("risk_level")).isEqualTo("ELEVATED");
        assertThat(row.get("evidence_hash").toString()).hasSize(64);
        assertThat(row.get("features_json").toString()).contains("amount_robust_z_peer");
        assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ? AND outcome = 'SUCCEEDED' AND attempt_no = 1", s.mlId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'DONE'", s.mlId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = ? AND action = 'ML_ASSESSMENT_SUCCEEDED' AND actor_type = 'SYSTEM'", s.mlId())).isEqualTo(1);
        var req = STUB.requests.stream().filter(r -> r.path().equals("/v1/score")).findFirst().orElseThrow();
        assertThat(req.authorization()).isEqualTo("Bearer " + TOKEN);
        assertThat(req.body()).contains("\"expectedSha256\"").contains("\"schema\":\"evidence-v1\"").doesNotContain(s.w().tenant().id().toString());
    }

    @Test
    void timeoutRetriesThenUnavailableNeverAScore() {
        Setup s = setup();
        STUB.reset(r -> new Resp(200, "{}", 2500)); // read timeout is 1 s
        runUntilTerminal(s.mlId());
        assertThat(status(s.mlId())).isEqualTo("UNAVAILABLE");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("TIMEOUT");
        assertNoScore(s.mlId());
        assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ? AND outcome = 'TIMEOUT'", s.mlId())).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'DEAD'", s.mlId())).isEqualTo(1);
    }

    @Test
    void transientFailureStaysPendingWithBackoffThenRecovers() {
        Setup s = setup();
        STUB.reset(r -> Resp.problem(503, "OVERLOADED"));
        worker.pollAndWait();
        assertThat(status(s.mlId())).isEqualTo("PENDING");
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'PENDING' AND attempts = 1 AND last_error_code = 'OVERLOADED'", s.mlId())).isEqualTo(1);
        STUB.reset(r -> MlStub.success(r, 0.1, 0.9));
        runUntilTerminal(s.mlId());
        assertThat(status(s.mlId())).isEqualTo("SUCCEEDED");
        assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ?", s.mlId())).isEqualTo(2);
    }

    @Test
    void serverErrorFailsAfterMaxAttempts() {
        Setup s = setup();
        STUB.reset(r -> Resp.problem(500, "INTERNAL_ERROR"));
        runUntilTerminal(s.mlId());
        assertThat(status(s.mlId())).isEqualTo("FAILED");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("INTERNAL_ERROR");
        assertNoScore(s.mlId());
    }

    @Test
    void overloadedAtMaxAttemptsIsUnavailable() {
        Setup s = setup();
        STUB.reset(r -> Resp.problem(503, "OVERLOADED"));
        runUntilTerminal(s.mlId());
        assertThat(status(s.mlId())).isEqualTo("UNAVAILABLE");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("OVERLOADED");
    }

    @Test
    void insufficientHistoryIsTerminalUnavailableOnFirstAttempt() {
        Setup s = setup();
        STUB.reset(r -> Resp.problem(422, "INSUFFICIENT_HISTORY"));
        worker.pollAndWait();
        assertThat(status(s.mlId())).isEqualTo("UNAVAILABLE");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("INSUFFICIENT_HISTORY");
        assertNoScore(s.mlId());
        assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ?", s.mlId())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'DONE'", s.mlId())).isEqualTo(1);
    }

    @Test
    void invalidBundleIsFailed() {
        Setup s = setup();
        STUB.reset(r -> Resp.problem(422, "INVALID_BUNDLE"));
        worker.pollAndWait();
        assertThat(status(s.mlId())).isEqualTo("FAILED");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("INVALID_BUNDLE");
        assertNoScore(s.mlId());
    }

    @Test
    void hashMismatchAndOtherModelErrorsAreUnavailableWithoutRetry() {
        for (Object[] c : new Object[][]{{409, "MODEL_HASH_MISMATCH"}, {409, "MODEL_INCOMPATIBLE"}, {404, "MODEL_NOT_FOUND"},
                {503, "MODEL_LOAD_FAILED"}, {403, "UNAUTHORIZED"}}) {
            Setup s = setup();
            STUB.reset(r -> Resp.problem((Integer) c[0], (String) c[1]));
            worker.pollAndWait();
            assertThat(status(s.mlId())).as("%s", c[1]).isEqualTo("UNAVAILABLE");
            assertThat(ml(s.mlId()).get("error_code")).isEqualTo(c[1]);
            assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ?", s.mlId())).isEqualTo(1);
            assertNoScore(s.mlId());
        }
    }

    @Test
    void metadataMismatchIsFailedModelMismatch() {
        Setup s = setup();
        STUB.reset(r -> Resp.json(200, MlStub.success(r, 0.95, 0.9).body().replaceAll("\"modelVersion\":\"[^\"]+\"", "\"modelVersion\":\"hgb-2099.1.1\"")));
        worker.pollAndWait();
        assertThat(status(s.mlId())).isEqualTo("FAILED");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("MODEL_MISMATCH");
        assertNoScore(s.mlId());

        Setup t = setup(); // threshold differs from the registry value
        STUB.reset(r -> MlStub.success(r, 0.95, 0.5));
        worker.pollAndWait();
        assertThat(ml(t.mlId()).get("error_code")).isEqualTo("MODEL_MISMATCH");

        Setup u = setup(); // riskLevel inconsistent with score >= threshold
        STUB.reset(r -> Resp.json(200, MlStub.success(r, 0.95, 0.9).body().replace("\"ELEVATED\"", "\"LOW\"")));
        worker.pollAndWait();
        assertThat(ml(u.mlId()).get("error_code")).isEqualTo("MODEL_MISMATCH");
    }

    @Test
    void garbageSuccessBodyIsInvalidResponseNeverZeroScore() {
        Setup s = setup();
        STUB.reset(r -> Resp.json(200, "{\"score\":\"high\"}"));
        worker.pollAndWait();
        assertThat(status(s.mlId())).isEqualTo("FAILED");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("ML_INVALID_RESPONSE");
        assertNoScore(s.mlId());
    }

    @Test
    void suspendedTenantWorkStillCompletes() {
        Setup s = setup();
        ApiClient admin = fx.login(fx.platformAdmin());
        assertThat(fx.suspend(admin, s.w().tenant()).status()).isEqualTo(200);
        STUB.reset(r -> MlStub.success(r, 0.2, 0.9));
        worker.pollAndWait();
        assertThat(status(s.mlId())).isEqualTo("SUCCEEDED");
    }

    @Test
    void completionWaitsForAHeldRevisionLock() throws Exception {
        Setup s = setup();
        STUB.reset(r -> MlStub.success(r, 0.2, 0.9));
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try (var st = c.prepareStatement("SELECT 1 FROM expense_revision WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id = ? AND id = ?")) {
                st.setString(1, s.w().tenant().id().toString());
                st.setString(2, s.e().revisionId().toString());
                st.executeQuery().close();
            }
            List<Future<?>> fs = worker.poll();
            Thread.sleep(1500);
            assertThat(status(s.mlId())).as("blocked by the decision's revision lock").isEqualTo("PENDING");
            assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'IN_PROGRESS'", s.mlId())).isEqualTo(1);
            c.commit();
            for (Future<?> f : fs) {
                f.get();
            }
        }
        assertThat(status(s.mlId())).isEqualTo("SUCCEEDED");
    }

    @Test
    void reaperAbandonsExhaustedTasksAndRequeuesTheOthers() {
        Setup s = setup();
        jdbc.sql("UPDATE outbox_task SET status='IN_PROGRESS', attempts=3, locked_by='dead-worker', locked_until=DATEADD(SECOND,-5,SYSUTCDATETIME()) WHERE payload_ref=:p")
                .param("p", s.mlId()).update();
        worker.reapOnce();
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'DEAD' AND last_error_code = 'WORKER_ABANDONED'", s.mlId())).isEqualTo(1);
        assertThat(status(s.mlId())).isEqualTo("UNAVAILABLE");
        assertThat(ml(s.mlId()).get("error_code")).isEqualTo("WORKER_ABANDONED");
        assertNoScore(s.mlId());
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = ? AND action = 'ML_ASSESSMENT_UNAVAILABLE'", s.mlId())).isEqualTo(1);
        worker.reapOnce(); // idempotent
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE resource_id = ? AND action = 'ML_ASSESSMENT_UNAVAILABLE'", s.mlId())).isEqualTo(1);

        Setup r = setup();
        jdbc.sql("UPDATE outbox_task SET status='IN_PROGRESS', attempts=1, locked_by='dead-worker', locked_until=DATEADD(SECOND,-5,SYSUTCDATETIME()) WHERE payload_ref=:p")
                .param("p", r.mlId()).update();
        worker.reapOnce();
        assertThat(count("SELECT COUNT(*) FROM outbox_task WHERE payload_ref = ? AND status = 'PENDING' AND attempts = 1", r.mlId())).isEqualTo(1);
        assertThat(status(r.mlId())).isEqualTo("PENDING");
    }

    @Test
    void staleWorkerResultIsDiscarded() {
        Setup s = setup();
        STUB.reset(r -> {
            // another worker takes over the task while this one is "scoring"
            jdbc.sql("UPDATE outbox_task SET locked_by = 'someone-else' WHERE payload_ref = :p").param("p", s.mlId()).update();
            return MlStub.success(r, 0.2, 0.9);
        });
        worker.pollAndWait();
        assertThat(status(s.mlId())).isEqualTo("PENDING");
        assertThat(count("SELECT COUNT(*) FROM ml_inference_attempt WHERE ml_assessment_id = ?", s.mlId())).isZero();
    }

    @Test
    void newModelAffectsOnlyNewInference() {
        Setup s = setup();
        STUB.reset(r -> MlStub.success(r, 0.2, 0.9));
        worker.pollAndWait();
        String oldVersion = (String) jdbc.sql("SELECT mv.version FROM ml_assessment a JOIN model_version mv ON mv.id = a.model_version_id WHERE a.id = :id")
                .param("id", s.mlId()).query().singleRow().get("version");
        UUID newModel = activeModel();
        Exp e2 = expense(s.w().tenant(), s.w().employee().membershipId(), "other", "20.00", LocalDate.of(2026, 10, 15), LocalDateTime.of(2026, 10, 16, 1, 0));
        UUID second = schedule(s.w().tenant(), e2);
        assertThat(ml(second).get("model_version_id").toString()).isEqualToIgnoringCase(newModel.toString());
        assertThat(jdbc.sql("SELECT mv.version FROM ml_assessment a JOIN model_version mv ON mv.id = a.model_version_id WHERE a.id = :id")
                .param("id", s.mlId()).query().singleRow().get("version")).isEqualTo(oldVersion);
        assertThat(((java.math.BigDecimal) ml(s.mlId()).get("score")).doubleValue()).isEqualTo(0.2);
    }
}
