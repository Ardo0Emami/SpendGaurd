package ai.spendguard.monitoring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import ai.spendguard.assessment.MlIntegrationTest;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Monitoring reconciliation (AC-10.4), cohort and feedback semantics (D16, AC-10.2, AC-10.5), drift and controlled shift (AC-10.3). */
class MonitoringIT extends MlIntegrationTest {

    private static final LocalDateTime FROM = LocalDateTime.of(2026, 11, 1, 0, 0);
    private static final String W = "?from=2026-11-01&to=2026-11-25";
    private static final String Q = W + "&feedbackAsOf=2026-11-25T00:00:00Z";

    private record T(TenantFx tenant, UserFx owner, UserFx reviewer, ApiClient client, UUID model) {}

    private T tenant(UUID model) {
        TenantFx t = fx.tenant();
        UserFx owner = fx.member(t, AppRole.EMPLOYEE);
        UserFx reviewer = fx.member(t, AppRole.REVIEWER);
        return new T(t, owner, reviewer, fx.login(reviewer), model);
    }

    /** Inserts expense + revision + ml_assessment; returns the assessment id. */
    private UUID assessment(T t, String status, Double score, String error, String qualifiers, String features, LocalDateTime created, LocalDateTime completed, boolean active) {
        Exp e = expense(t.tenant(), t.owner().membershipId(), "m", "10.00", LocalDate.of(2026, 10, 1), LocalDateTime.of(2026, 10, 2, 0, 0));
        UUID id = fx.id();
        BigDecimal s = score == null ? null : BigDecimal.valueOf(score).setScale(6, RoundingMode.HALF_UP);
        jdbc.sql("""
                        INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, model_version_id, status, is_active, generation, score, threshold,
                                                   risk_level, qualifiers_json, features_json, feature_schema_version, error_code, created_at, completed_at)
                        VALUES (:id, :t, :e, :r, :m, :st, :act, 0, :score, :thr, :risk, :q, :f, :fs, :err, :cr, :co)
                        """)
                .param("id", id).param("t", t.tenant().id()).param("e", e.expenseId()).param("r", e.revisionId()).param("m", t.model())
                .param("st", status).param("act", active).param("score", s).param("thr", s == null ? null : new BigDecimal("0.900000"))
                .param("risk", s == null ? null : (score >= 0.9 ? "ELEVATED" : "LOW")).param("q", qualifiers).param("f", features)
                .param("fs", features == null ? null : "fs-v1").param("err", error).param("cr", created).param("co", completed).update();
        return id;
    }

    private void attempt(T t, UUID mlId, int no, String outcome, String code, Integer latency, Integer serviceLatency, LocalDateTime at) {
        jdbc.sql("""
                        INSERT INTO ml_inference_attempt (id, tenant_id, ml_assessment_id, attempt_no, model_version_id, outcome, error_code, latency_ms,
                                                          service_latency_ms, correlation_id, started_at, finished_at)
                        VALUES (:id, :t, :a, :n, :m, :o, :c, :l, :sl, 'corr-monitoring', :at, :at)
                        """)
                .param("id", fx.id()).param("t", t.tenant().id()).param("a", mlId).param("n", no).param("m", t.model()).param("o", outcome)
                .param("c", code).param("l", latency).param("sl", serviceLatency).param("at", at).update();
    }

    private void feedback(T t, UUID mlId, String usefulness, LocalDateTime createdAt) {
        var row = jdbc.sql("SELECT expense_id, revision_id FROM ml_assessment WHERE id = :id").param("id", mlId).query().singleRow();
        jdbc.sql("""
                        INSERT INTO review_feedback (id, tenant_id, expense_id, revision_id, signal_type, usefulness, ml_assessment_id, model_version_id,
                                                     reviewer_membership_id, created_at)
                        VALUES (:id, :t, :e, :r, 'ML', :u, :ml, :m, :rev, :at)
                        """)
                .param("id", fx.id()).param("t", t.tenant().id()).param("e", row.get("expense_id")).param("r", row.get("revision_id")).param("u", usefulness)
                .param("ml", mlId).param("m", t.model()).param("rev", t.reviewer().membershipId()).param("at", createdAt).update();
    }

    private JsonNode summary(T t) {
        Response r = t.client().get(fx.path(t.tenant(), "/monitoring/summary" + Q));
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.node();
    }

    // ------------------------------------------------------------------------------------------------ reconciliation

    @Test
    void summaryReconcilesWithStoredRows() { // AC-10.4, AC-10.2 (usefulness), AC-10.5
        UUID model = model("hgb-2026.11.1", 0.9, null, true);
        T a = tenant(model);
        T b = tenant(model); // noise in another tenant must not change tenant A
        List<UUID> ok = new ArrayList<>();
        UUID superseded = null;
        for (int i = 1; i <= 40; i++) {
            LocalDateTime done = LocalDateTime.of(2026, 11, 10, 0, 0).plusMinutes(i);
            UUID id = assessment(a, "SUCCEEDED", i / 41.0, null, i % 10 == 0 ? "[\"LOW_PEER_HISTORY\"]" : "[]", "{\"amount_robust_z_peer\":1.0}", done, done, i != 40);
            attempt(a, id, 1, "SUCCEEDED", null, 10 * i, i, done);
            ok.add(id);
            if (i == 40) {
                superseded = id;
            }
        }
        // a reassessment superseded row 40: the new PENDING row is the active one, the old SUCCEEDED row stays in the cohort
        UUID fresh = assessment(a, "PENDING", null, null, null, null, LocalDateTime.of(2026, 11, 11, 0, 0), null, false);
        jdbc.sql("UPDATE ml_assessment SET superseded_by = :n WHERE id = :o").param("n", fresh).param("o", superseded).update();
        jdbc.sql("UPDATE ml_assessment SET is_active = 1 WHERE id = :n").param("n", fresh).update();
        for (int i = 0; i < 10; i++) {
            UUID id = assessment(a, "UNAVAILABLE", null, i < 6 ? "TIMEOUT" : "MODEL_NOT_FOUND", null, null, LocalDateTime.of(2026, 11, 12, 0, 0), LocalDateTime.of(2026, 11, 12, 0, 1), true);
            attempt(a, id, 1, i < 6 ? "TIMEOUT" : "BAD_ARTIFACT", i < 6 ? "TIMEOUT" : "MODEL_NOT_FOUND", i < 6 ? 1000 : 5, null, LocalDateTime.of(2026, 11, 12, 0, 0));
        }
        // outside the window: not counted anywhere
        UUID late = assessment(a, "SUCCEEDED", 0.95, null, "[]", "{}", LocalDateTime.of(2026, 12, 5, 0, 0), LocalDateTime.of(2026, 12, 5, 0, 0), true);
        attempt(a, late, 1, "SUCCEEDED", null, 99999, 1, LocalDateTime.of(2026, 12, 5, 0, 0));
        // feedback: 12 inside the cutoff, one after feedbackAsOf
        LocalDateTime fb = LocalDateTime.of(2026, 11, 20, 0, 0);
        String[] elevated = {"USEFUL", "USEFUL", "NOT_USEFUL", "INCONCLUSIVE"};           // assessments 37..40
        for (int k = 0; k < 4; k++) {
            feedback(a, ok.get(36 + k), elevated[k], fb);
        }
        String[] low = {"USEFUL", "USEFUL", "USEFUL", "USEFUL", "USEFUL", "NOT_USEFUL", "INCONCLUSIVE", "USEFUL"}; // assessments 1..8
        for (int k = 0; k < 8; k++) {
            feedback(a, ok.get(k), low[k], fb);
        }
        feedback(a, ok.get(8), "USEFUL", LocalDateTime.of(2026, 11, 30, 0, 0));
        // tenant B noise
        for (int i = 0; i < 7; i++) {
            UUID id = assessment(b, "SUCCEEDED", 0.97, null, "[]", "{}", LocalDateTime.of(2026, 11, 10, 1, i), LocalDateTime.of(2026, 11, 10, 1, i), true);
            attempt(b, id, 1, "SUCCEEDED", null, 7, 1, LocalDateTime.of(2026, 11, 10, 1, i));
            feedback(b, id, "NOT_USEFUL", fb);
        }

        JsonNode s = summary(a);
        assertThat(s.at("/cohort/size").asInt()).isEqualTo(40); // includes the superseded row
        assertThat(s.at("/cohort/includesSuperseded").asBoolean()).isTrue();
        assertThat(s.get("modelVersion").asText()).startsWith("hgb-2026.11.1");
        JsonNode inf = s.get("inference");
        assertThat(inf.get("attemptsTotal").asInt()).isEqualTo(50);
        assertThat(inf.get("attemptsSucceeded").asInt()).isEqualTo(40);
        assertThat(inf.get("attemptsFailed").asInt()).isEqualTo(10);
        assertThat(inf.at("/errorBreakdown/TIMEOUT").asInt()).isEqualTo(6);
        assertThat(inf.at("/errorBreakdown/MODEL_NOT_FOUND").asInt()).isEqualTo(4);
        assertThat(inf.at("/successRate/value").asDouble()).isEqualTo(0.8);
        assertThat(inf.at("/successRate/numerator").asInt()).isEqualTo(40);
        assertThat(inf.at("/successRate/denominator").asInt()).isEqualTo(50);
        assertThat(inf.at("/assessmentsByStatus/SUCCEEDED").asInt()).isEqualTo(39); // active rows only
        assertThat(inf.at("/assessmentsByStatus/PENDING").asInt()).isEqualTo(1);
        assertThat(inf.at("/assessmentsByStatus/UNAVAILABLE").asInt()).isEqualTo(10);
        assertThat(inf.at("/assessmentsByStatus/FAILED").asInt()).isZero();
        // nearest-rank over the 40 successful latencies 10,20,...,400: ceil(.5*40)=20th, ceil(.95*40)=38th
        assertThat(inf.at("/latencyMs/p50").asInt()).isEqualTo(200);
        assertThat(inf.at("/latencyMs/p95").asInt()).isEqualTo(380);
        assertThat(inf.at("/latencyMs/p99").isNull()).as("p99 only with >= 100 samples").isTrue();
        assertThat(inf.at("/latencyMs/max").asInt()).isEqualTo(400);
        assertThat(inf.at("/latencyMs/sampleSize").asInt()).isEqualTo(40);
        assertThat(inf.at("/serviceLatencyMs/p50").asInt()).isEqualTo(20);
        assertThat(inf.at("/serviceLatencyMs/max").asInt()).isEqualTo(40);

        JsonNode rd = s.get("riskDistribution");
        assertThat(rd.at("/levels/ELEVATED").asInt()).isEqualTo(4);
        assertThat(rd.at("/levels/LOW").asInt()).isEqualTo(36); // failed / unavailable inferences are in no level
        assertThat(rd.at("/elevatedRate/value").asDouble()).isEqualTo(0.1);
        assertThat(rd.at("/qualifiedShare/numerator").asInt()).isEqualTo(4);
        assertThat(rd.get("threshold").asDouble()).isEqualTo(0.9);
        // histogram against an independent SQL aggregate over the stored rows
        Map<Integer, Long> sql = new java.util.TreeMap<>();
        jdbc.sql("""
                        SELECT CASE WHEN score >= 1 THEN 9 ELSE CAST(FLOOR(score * 10) AS INT) END AS b, COUNT(*) AS n FROM ml_assessment
                        WHERE tenant_id = :t AND status = 'SUCCEEDED' AND completed_at >= '2026-11-01' AND completed_at < '2026-11-25' GROUP BY
                        CASE WHEN score >= 1 THEN 9 ELSE CAST(FLOOR(score * 10) AS INT) END
                        """).param("t", a.tenant().id()).query((rs, n) -> sql.put(rs.getInt("b"), rs.getLong("n"))).list();
        for (int bin = 0; bin < 10; bin++) {
            assertThat(rd.at("/scoreHistogram/" + bin + "/count").asLong()).as("bin %d", bin).isEqualTo(sql.getOrDefault(bin, 0L));
        }
        assertThat(rd.get("scoreHistogram")).hasSize(10);

        JsonNode f = s.get("feedback");
        assertThat(f.at("/coverage/numerator").asInt()).isEqualTo(12);
        assertThat(f.at("/coverage/denominator").asInt()).isEqualTo(40);
        assertThat(f.at("/coverage/value").asDouble()).isEqualTo(0.3);
        assertThat(f.at("/usefulness/ELEVATED/useful").asInt()).isEqualTo(2);
        assertThat(f.at("/usefulness/ELEVATED/notUseful").asInt()).isEqualTo(1);
        assertThat(f.at("/usefulness/ELEVATED/usefulRate/value").asDouble()).isEqualTo(0.6667);
        assertThat(f.at("/usefulness/ELEVATED/usefulRate/denominator").asInt()).isEqualTo(3);
        assertThat(f.at("/usefulness/ELEVATED/usefulRate/denominatorLabel").asText()).isEqualTo("useful+notUseful");
        assertThat(f.at("/usefulness/LOW/useful").asInt()).isEqualTo(6);
        assertThat(f.at("/usefulness/LOW/notUseful").asInt()).isEqualTo(1);
        assertThat(f.at("/usefulness/LOW/usefulRate/value").asDouble()).isEqualTo(0.8571);
        assertThat(f.get("inconclusive").asInt()).isEqualTo(2);
        assertThat(f.get("disclaimer").asText()).contains("not verified fraud ground truth");
        assertThat(s.get("feedbackAsOf").asText()).isEqualTo("2026-11-25T00:00:00.000Z");
        assertThat(s.at("/drift/status").asText()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(s.at("/drift/score").isNull()).isTrue();

        // the same request reproduces the same numbers
        assertThat(summary(a)).isEqualTo(s);

        // attempts list: traceable to the expense, filterable by outcome
        Response att = a.client().get(fx.path(a.tenant(), "/monitoring/inference-attempts" + W + "&status=TIMEOUT"));
        assertThat(att.status()).isEqualTo(200);
        assertThat(att.node("items")).hasSize(6);
        assertThat(att.node("items").get(0).get("expenseId").asText()).hasSize(36);
        assertThat(att.node("items").get(0).get("errorCode").asText()).isEqualTo("TIMEOUT");

        // platform overview: operational aggregates only
        ApiClient admin = fx.login(fx.platformAdmin());
        Response ops = admin.get("/api/v1/platform/ops/overview?from=2026-11-01&to=2026-11-25");
        assertThat(ops.status()).isEqualTo(200);
        assertThat(ops.raw()).doesNotContainIgnoringCase("amount").doesNotContainIgnoringCase("merchant").doesNotContain("expenseId");
        assertThat(ops.node("inferenceAttemptsByOutcome").get("SUCCEEDED").asInt()).isGreaterThanOrEqualTo(47);
        // access control
        assertThat(fx.login(fx.member(a.tenant(), AppRole.EMPLOYEE)).get(fx.path(a.tenant(), "/monitoring/summary" + Q)).status()).isEqualTo(403);
        assertThat(a.client().get(fx.path(a.tenant(), "/monitoring/summary?from=2026-11-25&to=2026-11-01")).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(a.client().get(fx.path(a.tenant(), "/monitoring/summary?bogus=1")).code()).isEqualTo("UNKNOWN_PARAMETER");
    }

    @Test
    void zeroDenominatorsAreUnavailableNeverZero() { // AC-10.2
        UUID model = model("hgb-2026.11.1", 0.9, null, true);
        T empty = tenant(model);
        JsonNode e = summary(empty);
        assertThat(e.at("/cohort/size").asInt()).isZero();
        for (String p : List.of("/inference/successRate", "/riskDistribution/elevatedRate", "/riskDistribution/qualifiedShare", "/feedback/coverage",
                "/feedback/usefulness/LOW/usefulRate", "/feedback/usefulness/ELEVATED/usefulRate")) {
            assertThat(e.at(p + "/value").isNull()).as(p).isTrue();
            assertThat(e.at(p + "/status").asText()).as(p).isEqualTo("UNAVAILABLE");
        }
        assertThat(e.at("/inference/latencyMs/status").asText()).isEqualTo("UNAVAILABLE");

        T noFeedback = tenant(model);
        for (int i = 0; i < 5; i++) {
            LocalDateTime d = LocalDateTime.of(2026, 11, 10, 0, i);
            attempt(noFeedback, assessment(noFeedback, "SUCCEEDED", 0.1 * i, null, "[]", "{}", d, d, true), 1, "SUCCEEDED", null, 5, 1, d);
        }
        JsonNode s = summary(noFeedback);
        assertThat(s.at("/feedback/usefulness/LOW/usefulRate/value").isNull()).isTrue();
        assertThat(s.at("/feedback/usefulness/LOW/usefulRate/status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(s.at("/feedback/coverage/value").asDouble()).isEqualTo(0.0); // 0 of 5 assessed: a real, non-null coverage
        assertThat(s.at("/feedback/coverage/status").asText()).isEqualTo("OK");
    }

    @Test
    void failedInferenceIsNeverCountedAsSuccess() { // AC-10.5
        UUID model = model("hgb-2026.11.1", 0.9, null, true);
        T t = tenant(model);
        LocalDateTime d = LocalDateTime.of(2026, 11, 10, 0, 0);
        for (String status : List.of("FAILED", "UNAVAILABLE")) {
            UUID id = assessment(t, status, null, "INTERNAL_ERROR", null, null, d, d, true);
            attempt(t, id, 1, "ERROR", "INTERNAL_ERROR", 12, null, d);
        }
        JsonNode s = summary(t);
        assertThat(s.at("/inference/attemptsSucceeded").asInt()).isZero();
        assertThat(s.at("/inference/attemptsFailed").asInt()).isEqualTo(2);
        assertThat(s.at("/inference/successRate/value").asDouble()).isEqualTo(0.0);
        assertThat(s.at("/cohort/size").asInt()).isZero();
        assertThat(s.at("/riskDistribution/levels/LOW").asInt()).isZero();
        assertThat(s.at("/inference/latencyMs/status").asText()).isEqualTo("UNAVAILABLE");
    }

    // ------------------------------------------------------------------------------------------------ drift

    private static final double[] BIN_VALUE = {-1, 0.5, 1.5, 2.5, 3.5, 4.5, 5.5, 6.5, 7.5, 8.5, 10};     // one value per feature bin (edges 0..9)
    private static final double[] SCORE_VALUE = {0.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9, 1.0};   // one value per score bin (edges 0.05..0.95)

    private static String reference() {
        String uniform = "[" + "0.0909090909090909,".repeat(10) + "0.0909090909090909]";
        String fEdges = "[0,1,2,3,4,5,6,7,8,9]";
        String feat = "{\"edges\":" + fEdges + ",\"proportions\":" + uniform + "}";
        return "{\"n\":3600,\"split\":\"validation\",\"score\":{\"edges\":[0.05,0.15,0.25,0.35,0.45,0.55,0.65,0.75,0.85,0.95],\"proportions\":" + uniform
                + "},\"features\":{\"amount_robust_z_peer\":" + feat + ",\"emp_cat_amount_ratio\":" + feat + ",\"emp_cnt_7d\":" + feat
                + ",\"merchant_tenant_log_rarity\":" + feat + "}}";
    }

    /** n rows spread over the 11 bins; the amount feature is multiplied by {@code scale} (the shift). */
    private void cohort(T t, int perBin, double scale, int bins) {
        LocalDateTime d = LocalDateTime.of(2026, 11, 10, 0, 0);
        for (int k = 0; k < bins; k++) {
            for (int i = 0; i < perBin; i++) {
                double v = BIN_VALUE[k];
                String f = "{\"amount_robust_z_peer\":" + v * scale + ",\"emp_cat_amount_ratio\":" + v + ",\"emp_cnt_7d\":" + v
                        + ",\"merchant_tenant_log_rarity\":" + v + ",\"log_amount\":3.0}";
                assessment(t, "SUCCEEDED", SCORE_VALUE[k], null, "[]", f, d, d, true);
            }
        }
    }

    private JsonNode drift(T t) {
        Response r = t.client().get(fx.path(t.tenant(), "/monitoring/drift" + W));
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        return r.node();
    }

    private double feature(JsonNode drift, String name) {
        for (JsonNode f : drift.get("features")) {
            if (f.get("name").asText().equals(name)) {
                return f.get("psi").asDouble();
            }
        }
        throw new AssertionError("feature missing: " + name);
    }

    @Test
    void controlRunIsStableAndAmountScaleShiftIsSignificant() { // AC-10.3
        UUID model = model("hgb-2026.11.1", 0.9, reference(), true);
        T control = tenant(model);
        cohort(control, 30, 1.0, 11);
        JsonNode c = drift(control);
        assertThat(c.get("status").asText()).isEqualTo("STABLE");
        assertThat(c.get("score").asDouble()).isLessThan(0.10);
        assertThat(feature(c, "amount_robust_z_peer")).isLessThan(0.10);
        assertThat(c.at("/reference/n").asInt()).isEqualTo(3600);
        assertThat(c.get("currentN").asInt()).isEqualTo(330);
        assertThat(c.at("/features/0/bins")).hasSize(11); // bin detail on the drift endpoint

        T shifted = tenant(model);
        cohort(shifted, 30, 2.2, 11); // amounts scaled by 2.2: the key feature moves, everything else is unchanged
        JsonNode s = drift(shifted);
        assertThat(s.get("status").asText()).isEqualTo("SIGNIFICANT_SHIFT");
        assertThat(feature(s, "amount_robust_z_peer")).isGreaterThan(0.25);
        assertThat(feature(s, "emp_cat_amount_ratio")).isLessThan(0.10);
        assertThat(s.get("score").asDouble()).isLessThan(0.10);
        // independent computation of the shifted feature's PSI from the stored values
        double[] actual = new double[11];
        for (int k = 0; k < 11; k++) {
            double v = BIN_VALUE[k] * 2.2;
            int bin = v <= 0 ? 0 : (v > 9 ? 10 : (int) Math.ceil(v));
            actual[bin] += 1.0 / 11;
        }
        double sum = 0;
        double e = 1.0 / 11;
        for (double a : actual) {
            double aa = Math.max(a, 1e-4);
            sum += (aa - e) * Math.log(aa / e);
        }
        // proportions are clipped at 1e-4 and renormalised in the implementation; the shifted mass is identical, so allow the tiny renormalisation
        assertThat(feature(s, "amount_robust_z_peer")).isCloseTo(sum, within(0.05));

        T tiny = tenant(model);
        cohort(tiny, 10, 2.2, 11); // n = 110 < 200
        JsonNode i = drift(tiny);
        assertThat(i.get("status").asText()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(i.get("score").isNull()).isTrue();

        // summary carries the same drift status
        assertThat(summary(shifted).at("/drift/status").asText()).isEqualTo("SIGNIFICANT_SHIFT");
    }

    @Test
    void missingReferenceIsInsufficientData() {
        UUID model = model("hgb-2026.11.1", 0.9, null, true);
        T t = tenant(model);
        cohort(t, 30, 1.0, 11);
        assertThat(drift(t).get("status").asText()).isEqualTo("INSUFFICIENT_DATA");
    }
}
