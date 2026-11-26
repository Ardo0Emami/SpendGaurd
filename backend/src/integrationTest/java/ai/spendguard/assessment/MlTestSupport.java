package ai.spendguard.assessment;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.assessment.ml.EvidenceBundleBuilder;
import ai.spendguard.assessment.ml.OutboxWorker;
import ai.spendguard.modelregistry.ModelRegistryService;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Base of the ML integration suites: real SQL Server, the whole application, and a programmable {@link MlStub} instead of the
 * Python service. The outbox scheduler is off in the test profile; tests drive the worker with {@code worker.pollAndWait()}.
 */
public abstract class MlTestSupport extends ApiIntegrationTest {

    public record Exp(UUID expenseId, UUID revisionId, UUID membershipId) {}

    @Autowired protected OutboxWorker worker;
    @Autowired protected MlAssessmentScheduler scheduler;
    @Autowired protected ModelRegistryService registry;
    @Autowired protected EvidenceBundleBuilder bundleBuilder;
    @Autowired protected TransactionTemplate tx;

    @BeforeEach
    void drainLeftoverTasks() {
        // leftovers of earlier tests must not be claimed by this test's worker polls
        jdbc.sql("UPDATE outbox_task SET status = 'DONE' WHERE status IN ('PENDING', 'IN_PROGRESS')").update();
    }

    // ------------------------------------------------------------------------------------------------ models

    /** Retires whatever is ACTIVE and inserts a new model (ACTIVE when requested). */
    protected UUID model(String version, double threshold, String referenceJson, boolean active) {
        if (active) {
            jdbc.sql("UPDATE model_version SET status = 'RETIRED', retired_at = SYSUTCDATETIME() WHERE status = 'ACTIVE'").update();
        }
        UUID id = fx.id();
        String sha = String.format("%064x", new java.math.BigInteger(256, ThreadLocalRandom.current()));
        String meta = "{\"modelVersion\":\"" + version + "\"" + (referenceJson == null ? "" : ",\"referenceDistribution\":" + referenceJson) + "}";
        jdbc.sql("""
                        INSERT INTO model_version (id, version, algorithm, sha256, artifact_uri, feature_schema_version, threshold, metadata_json,
                                                   status, registered_at, activated_at)
                        VALUES (:id, :v, 'hgb', :sha, 'models/x', 'fs-v1', :thr, :meta, :st, SYSUTCDATETIME(), :act)
                        """)
                .param("id", id).param("v", version + "-" + Long.toHexString(ThreadLocalRandom.current().nextLong() & 0xFFFFFFFFFFL)).param("sha", sha).param("thr", BigDecimal.valueOf(threshold))
                .param("meta", meta).param("st", active ? "ACTIVE" : "REGISTERED").param("act", active ? LocalDateTime.now(ZoneOffset.UTC) : null).update();
        return id;
    }

    protected UUID activeModel() {
        return model("hgb-2026.11.1", 0.9, null, true);
    }

    protected void noActiveModel() {
        jdbc.sql("UPDATE model_version SET status = 'RETIRED', retired_at = SYSUTCDATETIME() WHERE status = 'ACTIVE'").update();
    }

    protected String versionOf(UUID modelId) {
        return jdbc.sql("SELECT version FROM model_version WHERE id = :id").param("id", modelId).query(String.class).single();
    }

    // ------------------------------------------------------------------------------------------------ expenses

    protected Exp expense(TenantFx t, UUID membershipId, String merchant, String amount, LocalDate td, LocalDateTime submittedAt) {
        return expense(t, membershipId, "HOTEL", merchant, amount, td, submittedAt);
    }

    protected Exp expense(TenantFx t, UUID membershipId, String category, String merchant, String amount, LocalDate td, LocalDateTime submittedAt) {
        UUID expenseId = fx.id();
        UUID revisionId = fx.id();
        jdbc.sql("""
                        INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no, last_submitted_revision_no, last_submitted_at)
                        VALUES (:id, :t, :m, 'SUBMITTED', 1, 1, :at)
                        """).param("id", expenseId).param("t", t.id()).param("m", membershipId).param("at", submittedAt).update();
        insertRevision(t, expenseId, revisionId, membershipId, 1, category, merchant, amount, td, submittedAt);
        return new Exp(expenseId, revisionId, membershipId);
    }

    protected UUID insertRevision(TenantFx t, UUID expenseId, UUID revisionId, UUID membershipId, int no, String category, String merchant,
                                  String amount, LocalDate td, LocalDateTime submittedAt) {
        jdbc.sql("""
                        INSERT INTO expense_revision (id, tenant_id, expense_id, employee_membership_id, revision_no, transaction_date, category_code,
                            merchant, merchant_normalized, amount, currency, country, description, employee_role_code, submitted_at)
                        VALUES (:id, :t, :e, :m, :no, :td, :cat, :mer, :mer, :amt, 'CAD', 'CA', N'synthetic', 'STAFF', :at)
                        """).param("id", revisionId).param("t", t.id()).param("e", expenseId).param("m", membershipId).param("no", no)
                .param("td", td).param("cat", category).param("mer", merchant).param("amt", new BigDecimal(amount)).param("at", submittedAt).update();
        return revisionId;
    }

    protected UUID schedule(TenantFx t, Exp e) {
        return tx.execute(s -> scheduler.scheduleInitial(t.id(), e.expenseId(), e.revisionId()));
    }

    /** A reviewer member and an employee member (the expense owner) of a fresh tenant. */
    public record World(TenantFx tenant, UserFx reviewer, UserFx employee, ApiClient reviewerClient) {}

    protected World world() {
        TenantFx t = fx.tenant();
        UserFx reviewer = fx.member(t, ai.spendguard.shared.security.AppRole.REVIEWER);
        UserFx employee = fx.member(t, ai.spendguard.shared.security.AppRole.EMPLOYEE);
        return new World(t, reviewer, employee, fx.login(reviewer));
    }

    // ------------------------------------------------------------------------------------------------ reads

    protected Map<String, Object> ml(UUID id) {
        return jdbc.sql("SELECT * FROM ml_assessment WHERE id = :id").param("id", id).query().singleRow();
    }

    protected String status(UUID id) {
        return (String) ml(id).get("status");
    }

    protected void setState(UUID id, String status, String errorCode) {
        if ("SUCCEEDED".equals(status)) {
            jdbc.sql("UPDATE ml_assessment SET status='SUCCEEDED', score=0.5, threshold=0.9, risk_level='LOW', completed_at=SYSUTCDATETIME(), "
                    + "model_version_id = COALESCE(model_version_id, :m) WHERE id=:id").param("m", activeModel()).param("id", id).update();
        } else if ("PENDING".equals(status)) {
            return;
        } else {
            jdbc.sql("UPDATE ml_assessment SET status=:s, error_code=:c, completed_at=SYSUTCDATETIME() WHERE id=:id")
                    .param("s", status).param("c", errorCode).param("id", id).update();
        }
    }

    protected void runUntilTerminal(UUID mlId) {
        for (int i = 0; i < 10 && "PENDING".equals(status(mlId)); i++) {
            worker.pollAndWait();
        }
    }

    protected long count(String sql, Object... params) {
        var q = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) {
            q = q.param(params[i]);
        }
        return q.query(Long.class).single();
    }

    // ------------------------------------------------------------------------------------------------ HTTP with Idempotency-Key

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** POST that reuses the session and CSRF cookies of an {@link ApiClient} and adds an Idempotency-Key. */
    protected ApiClient.Response postIdem(ApiClient c, String path, String body, String key) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json").header("Accept", "application/json")
                    .header("Cookie", ApiClient.SESSION_COOKIE + "=" + c.cookie(ApiClient.SESSION_COOKIE) + "; " + ApiClient.CSRF_COOKIE + "=" + c.cookie(ApiClient.CSRF_COOKIE))
                    .header("X-XSRF-TOKEN", c.cookie(ApiClient.CSRF_COOKIE))
                    .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body));
            if (key != null) {
                b.header("Idempotency-Key", key);
            }
            HttpResponse<String> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            var json = res.body().isBlank() ? null : new com.fasterxml.jackson.databind.ObjectMapper().readTree(res.body());
            return new ApiClient.Response(res.statusCode(), res.headers().map(), res.body(), json);
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    protected String mlPath(TenantFx t, Exp e, String suffix) {
        return fx.path(t, "/expenses/" + e.expenseId() + "/revisions/1/assessments/ml" + suffix);
    }

    protected static String key() {
        return "idem-" + UUID.randomUUID();
    }

    protected static List<String> none() {
        return List.of();
    }

    protected void assertNoScore(UUID mlId) {
        Map<String, Object> r = ml(mlId);
        assertThat(r.get("score")).as("a failed/unavailable assessment never carries a score").isNull();
        assertThat(r.get("risk_level")).isNull();
    }
}
