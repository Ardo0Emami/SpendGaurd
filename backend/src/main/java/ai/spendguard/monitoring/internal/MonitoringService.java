package ai.spendguard.monitoring.internal;

import ai.spendguard.modelregistry.ModelRegistryService;
import ai.spendguard.modelregistry.ModelVersionView;
import ai.spendguard.monitoring.Psi;
import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Monitoring read model (08 section 7, 10 section 4.5). Every number is an aggregate over stored ml_inference_attempt /
 * ml_assessment / review_feedback rows (reproducible, AC-10.4). Cohort (D16) = SUCCEEDED rows by completed_at in [from,to)
 * of the model version, superseded rows included. Zero denominators are null + UNAVAILABLE, never 0.
 */
@Service
class MonitoringService {

    static final String DISCLAIMER = "Reviewer feedback is not verified fraud ground truth, usefulness is not model accuracy";
    static final List<String> DRIFT_FEATURES = List.of("amount_robust_z_peer", "emp_cat_amount_ratio", "emp_cnt_7d", "merchant_tenant_log_rarity");

    record Window(LocalDateTime from, LocalDateTime to) {}

    private final JdbcClient jdbc;
    private final ModelRegistryService models;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final SpendGuardProperties props;

    MonitoringService(JdbcClient jdbc, ModelRegistryService models, ObjectMapper mapper, Clock clock, SpendGuardProperties props) {
        this.jdbc = jdbc;
        this.models = models;
        this.mapper = mapper;
        this.clock = clock;
        this.props = props;
    }

    // ------------------------------------------------------------------------------------------------ params

    Window window(String from, String to) {
        LocalDateTime t = to == null ? Wire.utc(clock) : instant(to, "to");
        LocalDateTime f = from == null ? t.minusDays(30) : instant(from, "from");
        if (!t.isAfter(f) || java.time.Duration.between(f, t).toDays() > 366) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Invalid range: to must be after from and the span at most 366 days.");
        }
        return new Window(f, t);
    }

    LocalDateTime instant(String s, String field) {
        try {
            return LocalDateTime.ofInstant(Instant.parse(s), ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            try {
                return LocalDate.parse(s).atStartOfDay();
            } catch (DateTimeParseException e2) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "Invalid " + field + ": expected an ISO date or instant.");
            }
        }
    }

    /** Explicit version, else the ACTIVE one, else null (all versions). */
    ModelVersionView resolveModel(String version) {
        if (version != null) {
            return models.byVersion(version).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The model version was not found."));
        }
        return models.active().orElse(null);
    }

    // ------------------------------------------------------------------------------------------------ summary

    ObjectNode summary(UUID tenantId, Window w, ModelVersionView model, LocalDateTime feedbackAsOf) {
        String mf = model == null ? "" : " AND %s = :mv";
        ObjectNode out = mapper.createObjectNode();
        ObjectNode period = out.putObject("period");
        period.put("from", Wire.ts(w.from()));
        period.put("to", Wire.ts(w.to()));
        out.put("modelVersion", model == null ? null : model.version());

        // cohort rows (SUCCEEDED, completed_at in [from,to))
        record Row(UUID id, BigDecimal score, String risk, boolean qualified, String features) {}
        var cq = jdbc.sql("""
                        SELECT id, score, risk_level, qualifiers_json, features_json FROM ml_assessment
                        WHERE tenant_id = :t AND status = 'SUCCEEDED' AND completed_at >= :from AND completed_at < :to""" + mf.formatted("model_version_id"))
                .param("t", tenantId).param("from", w.from()).param("to", w.to());
        if (model != null) {
            cq = cq.param("mv", model.id());
        }
        List<Row> cohort = cq.query((rs, n) -> new Row(UUID.fromString(rs.getString("id")), rs.getBigDecimal("score"), rs.getString("risk_level"),
                rs.getString("qualifiers_json") != null && !"[]".equals(rs.getString("qualifiers_json")), rs.getString("features_json"))).list();

        ObjectNode c = out.putObject("cohort");
        c.put("definition", "ml_assessment rows with status SUCCEEDED and completedAt in [from,to) for this model version, including superseded rows");
        c.put("completedAtFrom", Wire.ts(w.from()));
        c.put("completedAtTo", Wire.ts(w.to()));
        c.put("includesSuperseded", true);
        c.put("size", cohort.size());

        out.set("inference", inference(tenantId, w, model, mf));

        ObjectNode rd = out.putObject("riskDistribution");
        rd.put("basis", "SUCCEEDED_ONLY");
        rd.put("threshold", model == null ? null : model.threshold());
        long elevated = cohort.stream().filter(r -> "ELEVATED".equals(r.risk())).count();
        ObjectNode levels = rd.putObject("levels");
        levels.put("LOW", cohort.size() - elevated);
        levels.put("ELEVATED", elevated);
        rd.set("elevatedRate", rate(elevated, cohort.size()));
        rd.set("qualifiedShare", rate(cohort.stream().filter(Row::qualified).count(), cohort.size()));
        long[] bins = new long[10];
        cohort.forEach(r -> bins[Math.min(9, r.score().multiply(BigDecimal.TEN).intValue())]++);
        ArrayNode hist = rd.putArray("scoreHistogram");
        for (int i = 0; i < 10; i++) {
            hist.addObject().put("from", i / 10.0).put("to", (i + 1) / 10.0).put("count", bins[i]);
        }

        out.put("feedbackAsOf", Wire.ts(feedbackAsOf));
        out.set("feedback", feedback(tenantId, w, model, feedbackAsOf, cohort.size()));

        out.set("drift", drift(model, cohort.stream().map(r -> new double[]{r.score().doubleValue()}).toList(),
                cohort.stream().map(Row::features).toList(), false));
        return out;
    }

    private ObjectNode inference(UUID tenantId, Window w, ModelVersionView model, String mf) {
        record Att(String outcome, String code, Integer latency, Integer serviceLatency) {}
        var q = jdbc.sql("""
                        SELECT outcome, error_code, latency_ms, service_latency_ms FROM ml_inference_attempt
                        WHERE tenant_id = :t AND started_at >= :from AND started_at < :to""" + mf.formatted("model_version_id"))
                .param("t", tenantId).param("from", w.from()).param("to", w.to());
        if (model != null) {
            q = q.param("mv", model.id());
        }
        List<Att> atts = q.query((rs, n) -> new Att(rs.getString("outcome"), rs.getString("error_code"), (Integer) rs.getObject("latency_ms"),
                (Integer) rs.getObject("service_latency_ms"))).list();
        ObjectNode o = mapper.createObjectNode();
        long ok = atts.stream().filter(a -> "SUCCEEDED".equals(a.outcome())).count();
        o.put("attemptsTotal", atts.size());
        o.put("attemptsSucceeded", ok);
        o.put("attemptsFailed", atts.size() - ok);
        Map<String, Long> breakdown = new TreeMap<>();
        atts.stream().filter(a -> !"SUCCEEDED".equals(a.outcome()))
                .forEach(a -> breakdown.merge(a.code() == null ? a.outcome() : a.code(), 1L, Long::sum));
        ObjectNode eb = o.putObject("errorBreakdown");
        breakdown.forEach(eb::put);
        o.set("successRate", rate(ok, atts.size()));

        var sq = jdbc.sql("""
                        SELECT status, COUNT(*) AS n FROM ml_assessment
                        WHERE tenant_id = :t AND is_active = 1 AND created_at >= :from AND created_at < :to""" + mf.formatted("model_version_id") + " GROUP BY status")
                .param("t", tenantId).param("from", w.from()).param("to", w.to());
        if (model != null) {
            sq = sq.param("mv", model.id());
        }
        Map<String, Long> byStatus = new LinkedHashMap<>(Map.of("PENDING", 0L, "SUCCEEDED", 0L, "FAILED", 0L, "UNAVAILABLE", 0L));
        sq.query((rs, n) -> byStatus.put(rs.getString("status"), rs.getLong("n"))).list();
        ObjectNode bs = o.putObject("assessmentsByStatus");
        new TreeMap<>(byStatus).forEach(bs::put);

        List<Integer> lat = atts.stream().filter(a -> "SUCCEEDED".equals(a.outcome()) && a.latency() != null).map(Att::latency).sorted().toList();
        List<Integer> slat = atts.stream().filter(a -> "SUCCEEDED".equals(a.outcome()) && a.serviceLatency() != null).map(Att::serviceLatency).sorted().toList();
        o.set("latencyMs", latency(lat, true));
        o.set("serviceLatencyMs", latency(slat, false));
        return o;
    }

    private ObjectNode latency(List<Integer> sorted, boolean withP99) {
        ObjectNode n = mapper.createObjectNode();
        if (sorted.isEmpty()) {
            n.put("status", "UNAVAILABLE");
            return n;
        }
        n.put("p50", nearestRank(sorted, 0.50));
        n.put("p95", nearestRank(sorted, 0.95));
        if (withP99) {
            if (sorted.size() >= 100) {
                n.put("p99", nearestRank(sorted, 0.99));
            } else {
                n.putNull("p99");
            }
        }
        n.put("max", sorted.get(sorted.size() - 1));
        n.put("sampleSize", sorted.size());
        return n;
    }

    /** Nearest rank: the ceil(p*n)-th smallest value (08 section 7.1), so SQL, Python and tests agree. */
    static int nearestRank(List<Integer> sorted, double p) {
        int rank = (int) Math.ceil(p * sorted.size() - 1e-9);
        return sorted.get(Math.max(1, rank) - 1);
    }

    ObjectNode rate(long num, long den) {
        ObjectNode r = mapper.createObjectNode();
        if (den == 0) {
            r.putNull("value");
            r.put("status", "UNAVAILABLE");
            r.put("numerator", 0);
            r.put("denominator", 0);
            return r;
        }
        r.put("value", BigDecimal.valueOf(num).divide(BigDecimal.valueOf(den), 4, RoundingMode.HALF_UP));
        r.put("status", "OK");
        r.put("numerator", num);
        r.put("denominator", den);
        return r;
    }

    private ObjectNode feedback(UUID tenantId, Window w, ModelVersionView model, LocalDateTime asOf, int cohortSize) {
        record Fb(UUID assessment, String risk, String usefulness) {}
        var q = jdbc.sql("""
                        SELECT f.ml_assessment_id, a.risk_level, f.usefulness
                        FROM review_feedback f
                        JOIN ml_assessment a ON a.tenant_id = f.tenant_id AND a.id = f.ml_assessment_id
                        WHERE f.tenant_id = :t AND f.signal_type = 'ML' AND f.created_at <= :asOf
                          AND a.status = 'SUCCEEDED' AND a.completed_at >= :from AND a.completed_at < :to"""
                        + (model == null ? "" : " AND a.model_version_id = :mv"))
                .param("t", tenantId).param("asOf", asOf).param("from", w.from()).param("to", w.to());
        if (model != null) {
            q = q.param("mv", model.id());
        }
        List<Fb> fbs = q.query((rs, n) -> new Fb(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getString(3))).list();
        ObjectNode o = mapper.createObjectNode();
        Set<UUID> covered = new HashSet<>();
        fbs.forEach(f -> covered.add(f.assessment()));
        ObjectNode cov = rate(covered.size(), cohortSize);
        cov.put("label", "cohort assessments with at least one ML feedback record");
        o.set("coverage", cov);
        ObjectNode u = o.putObject("usefulness");
        for (String level : List.of("LOW", "ELEVATED")) {
            long useful = fbs.stream().filter(f -> level.equals(f.risk()) && "USEFUL".equals(f.usefulness())).count();
            long notUseful = fbs.stream().filter(f -> level.equals(f.risk()) && "NOT_USEFUL".equals(f.usefulness())).count();
            ObjectNode l = u.putObject(level);
            l.put("useful", useful);
            l.put("notUseful", notUseful);
            ObjectNode ur = rate(useful, useful + notUseful);
            ur.put("denominatorLabel", "useful+notUseful");
            l.set("usefulRate", ur);
        }
        o.put("inconclusive", fbs.stream().filter(f -> "INCONCLUSIVE".equals(f.usefulness())).count());
        o.put("disclaimer", DISCLAIMER);
        return o;
    }

    // ------------------------------------------------------------------------------------------------ drift

    ObjectNode driftReport(UUID tenantId, Window w, ModelVersionView model) {
        var q = jdbc.sql("""
                        SELECT score, features_json FROM ml_assessment
                        WHERE tenant_id = :t AND status = 'SUCCEEDED' AND completed_at >= :from AND completed_at < :to"""
                        + (model == null ? "" : " AND model_version_id = :mv"))
                .param("t", tenantId).param("from", w.from()).param("to", w.to());
        if (model != null) {
            q = q.param("mv", model.id());
        }
        List<Object[]> rows = q.query((rs, n) -> new Object[]{rs.getBigDecimal("score").doubleValue(), rs.getString("features_json")}).list();
        return drift(model, rows.stream().map(r -> new double[]{(double) r[0]}).toList(), rows.stream().map(r -> (String) r[1]).toList(), true);
    }

    /** PSI of score and the key features against metadata.referenceDistribution (08 section 7.3). */
    ObjectNode drift(ModelVersionView model, List<double[]> scores, List<String> featuresJson, boolean detail) {
        ObjectNode d = mapper.createObjectNode();
        d.put("metric", "PSI");
        d.put("currentN", scores.size());
        d.put("minimumCurrentN", Psi.MIN_CURRENT);
        d.put("caveat", "Reference is pooled synthetic validation data; PSI is an indication, not an alarm.");
        JsonNode ref = null;
        if (model != null) {
            try {
                ref = mapper.readTree(model.metadataJson()).path("referenceDistribution");
            } catch (IOException e) {
                ref = null;
            }
        }
        long nRef = ref == null ? 0 : ref.path("n").asLong(0);
        if (ref != null && !ref.isMissingNode()) {
            d.putObject("reference").put("split", ref.path("split").asText(null)).put("n", nRef);
        }
        if (ref == null || ref.isMissingNode() || nRef < Psi.MIN_REFERENCE || scores.size() < Math.max(Psi.MIN_CURRENT, props.monitoring().minReferenceRows())) {
            d.put("status", "INSUFFICIENT_DATA");
            d.putNull("score");
            d.putArray("features");
            return d;
        }
        double worst = 0;
        double scorePsi = metric(ref.path("score"), scores.stream().map(a -> a[0]).toList(), null, detail);
        worst = scorePsi;
        d.put("score", round(scorePsi));
        ArrayNode feats = d.putArray("features");
        List<JsonNode> parsed = new ArrayList<>();
        for (String fj : featuresJson) {
            try {
                parsed.add(mapper.readTree(fj));
            } catch (IOException | RuntimeException e) {
                parsed.add(mapper.createObjectNode());
            }
        }
        for (String name : DRIFT_FEATURES) {
            JsonNode fr = ref.path("features").path(name);
            if (fr.isMissingNode()) {
                continue;
            }
            List<Double> vals = parsed.stream().filter(p -> p.path(name).isNumber()).map(p -> p.get(name).asDouble()).toList();
            if (vals.isEmpty()) {
                continue;
            }
            ObjectNode f = feats.addObject();
            f.put("name", name);
            double p = metric(fr, vals, f, detail);
            f.put("psi", round(p));
            f.put("status", Psi.state(p));
            worst = Math.max(worst, p);
        }
        d.put("status", Psi.state(worst));
        return d;
    }

    private double metric(JsonNode ref, List<Double> values, ObjectNode into, boolean detail) {
        double[] edges = new double[ref.get("edges").size()];
        for (int i = 0; i < edges.length; i++) {
            edges[i] = ref.get("edges").get(i).asDouble();
        }
        double[] expected = new double[ref.get("proportions").size()];
        for (int i = 0; i < expected.length; i++) {
            expected[i] = ref.get("proportions").get(i).asDouble();
        }
        double[] actual = Psi.proportions(edges, values);
        if (detail && into != null) {
            ArrayNode bins = into.putArray("bins");
            for (int i = 0; i < expected.length; i++) {
                bins.addObject().put("index", i).put("expected", expected[i]).put("actual", actual[i]);
            }
        }
        return Psi.psi(expected, actual);
    }

    private static double round(double v) {
        return BigDecimal.valueOf(v).setScale(4, RoundingMode.HALF_UP).doubleValue();
    }

    // ------------------------------------------------------------------------------------------------ attempts list

    ObjectNode attempts(UUID tenantId, Window w, String outcome, ModelVersionView model, Long beforeSeq, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT TOP (:lim) i.seq, i.outcome, i.error_code, i.latency_ms, i.started_at, i.attempt_no, a.id AS assessment_id,
                       a.expense_id, r.revision_no, mv.version
                FROM ml_inference_attempt i
                JOIN ml_assessment a ON a.tenant_id = i.tenant_id AND a.id = i.ml_assessment_id
                JOIN expense_revision r ON r.tenant_id = a.tenant_id AND r.id = a.revision_id
                LEFT JOIN model_version mv ON mv.id = i.model_version_id
                WHERE i.tenant_id = :t AND i.started_at >= :from AND i.started_at < :to""");
        if (outcome != null) {
            sql.append(" AND i.outcome = :o");
        }
        if (model != null) {
            sql.append(" AND i.model_version_id = :mv");
        }
        if (beforeSeq != null) {
            sql.append(" AND i.seq < :before");
        }
        sql.append(" ORDER BY i.seq DESC");
        var q = jdbc.sql(sql.toString()).param("lim", limit + 1).param("t", tenantId).param("from", w.from()).param("to", w.to());
        if (outcome != null) {
            q = q.param("o", outcome);
        }
        if (model != null) {
            q = q.param("mv", model.id());
        }
        if (beforeSeq != null) {
            q = q.param("before", beforeSeq);
        }
        List<ObjectNode> items = new ArrayList<>(q.query((rs, n) -> {
            ObjectNode o = mapper.createObjectNode();
            o.put("seq", rs.getLong("seq"));
            o.put("status", rs.getString("outcome"));
            o.put("errorCode", rs.getString("error_code"));
            o.put("latencyMs", (Integer) rs.getObject("latency_ms"));
            o.put("attemptNo", rs.getInt("attempt_no"));
            o.put("mlAssessmentId", rs.getString("assessment_id").toLowerCase());
            o.put("expenseId", rs.getString("expense_id").toLowerCase());
            o.put("revisionNo", rs.getInt("revision_no"));
            o.put("modelVersion", rs.getString("version"));
            o.put("startedAt", Wire.ts(rs.getObject("started_at", LocalDateTime.class)));
            return o;
        }).list());
        ObjectNode res = mapper.createObjectNode();
        boolean more = items.size() > limit;
        if (more) {
            items.remove(limit);
        }
        res.set("items", mapper.valueToTree(items));
        res.put("lastSeq", items.isEmpty() ? null : items.get(items.size() - 1).get("seq").asLong());
        res.put("more", more);
        return res;
    }

    // ------------------------------------------------------------------------------------------------ platform ops

    /** Cross-tenant operational aggregates only: no amounts, merchants, expense ids or tenant record data. */
    ObjectNode opsOverview(Window w) {
        ObjectNode o = mapper.createObjectNode();
        ObjectNode tenants = o.putObject("tenantsByStatus");
        jdbc.sql("SELECT status, COUNT(*) AS n FROM tenant GROUP BY status ORDER BY status")
                .query((rs, n) -> {
                    tenants.put(rs.getString("status"), rs.getLong("n"));
                    return 0;
                }).list();
        ObjectNode att = o.putObject("inferenceAttemptsByOutcome");
        jdbc.sql("SELECT outcome, COUNT(*) AS n FROM ml_inference_attempt WHERE started_at >= :f AND started_at < :t GROUP BY outcome ORDER BY outcome")
                .param("f", w.from()).param("t", w.to())
                .query((rs, n) -> {
                    att.put(rs.getString("outcome"), rs.getLong("n"));
                    return 0;
                }).list();
        List<Integer> lat = jdbc.sql("SELECT latency_ms FROM ml_inference_attempt WHERE outcome = 'SUCCEEDED' AND latency_ms IS NOT NULL AND started_at >= :f AND started_at < :t ORDER BY latency_ms")
                .param("f", w.from()).param("t", w.to()).query(Integer.class).list();
        o.set("latencyMs", latency(lat, true));
        return o;
    }
}
