package ai.spendguard.assessment.ml;

import ai.spendguard.shared.time.Wire;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Wire form of {@code MlAssessment} (10 section 3.6): the active row and superseded rows of a revision, optionally with attempts. */
@Component
class MlAssessmentReader {

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    MlAssessmentReader(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    List<ObjectNode> forRevision(UUID tenantId, UUID revisionId, boolean attempts) {
        return list(tenantId, "a.revision_id = :x", revisionId, attempts);
    }

    ObjectNode one(UUID tenantId, UUID assessmentId) {
        return list(tenantId, "a.id = :x", assessmentId, false).get(0);
    }

    private List<ObjectNode> list(UUID tenantId, String where, UUID x, boolean attempts) {
        return jdbc.sql("""
                        SELECT a.id, a.status, a.is_active, a.superseded_by, a.generation, a.score, a.threshold, a.risk_level, a.qualifiers_json,
                               a.signals_json, a.error_code, a.created_at, a.completed_at, mv.version AS model_version
                        FROM ml_assessment a LEFT JOIN model_version mv ON mv.id = a.model_version_id
                        WHERE a.tenant_id = :t AND %s ORDER BY a.created_at DESC, a.id
                        """.formatted(where))
                .param("t", tenantId).param("x", x)
                .query((rs, n) -> {
                    ObjectNode o = mapper.createObjectNode();
                    String status = rs.getString("status");
                    String err = rs.getString("error_code");
                    boolean active = rs.getBoolean("is_active");
                    o.put("id", rs.getString("id").toLowerCase());
                    o.put("status", status);
                    o.put("score", rs.getBigDecimal("score"));
                    o.put("riskLevel", rs.getString("risk_level"));
                    o.put("threshold", rs.getBigDecimal("threshold"));
                    ArrayNode q = (ArrayNode) parse(rs.getString("qualifiers_json"), mapper.createArrayNode());
                    o.put("qualified", !q.isEmpty());
                    o.set("qualifiers", q);
                    o.put("modelVersion", rs.getString("model_version"));
                    JsonNode sig = parse(rs.getString("signals_json"), mapper.createObjectNode()).path("signals");
                    o.set("signals", sig.isMissingNode() ? mapper.createArrayNode() : sig);
                    o.put("isActive", active);
                    o.put("supersededBy", rs.getString("superseded_by") == null ? null : rs.getString("superseded_by").toLowerCase());
                    o.put("errorCode", err);
                    o.put("generation", rs.getInt("generation"));
                    o.put("retryable", active && ("FAILED".equals(status) || ("UNAVAILABLE".equals(status) && !"INSUFFICIENT_HISTORY".equals(err))));
                    o.put("createdAt", Wire.ts(rs.getObject("created_at", java.time.LocalDateTime.class)));
                    o.put("completedAt", Wire.ts(rs.getObject("completed_at", java.time.LocalDateTime.class)));
                    return o;
                }).list().stream().peek(o -> {
                    if (attempts) {
                        ArrayNode arr = mapper.createArrayNode();
                        jdbc.sql("""
                                        SELECT attempt_no, outcome, http_status, error_code, latency_ms, started_at, finished_at
                                        FROM ml_inference_attempt WHERE tenant_id = :t AND ml_assessment_id = :a ORDER BY attempt_no
                                        """)
                                .param("t", tenantId).param("a", UUID.fromString(o.get("id").asText()))
                                .query((rs, n) -> {
                                    ObjectNode at = mapper.createObjectNode();
                                    at.put("attemptNo", rs.getInt("attempt_no"));
                                    at.put("status", rs.getString("outcome"));
                                    at.put("errorCode", rs.getString("error_code"));
                                    at.put("latencyMs", (Integer) rs.getObject("latency_ms"));
                                    at.put("startedAt", Wire.ts(rs.getObject("started_at", java.time.LocalDateTime.class)));
                                    at.put("finishedAt", Wire.ts(rs.getObject("finished_at", java.time.LocalDateTime.class)));
                                    return at;
                                }).list().forEach(arr::add);
                        o.set("attempts", arr);
                    }
                }).toList();
    }

    private JsonNode parse(String json, JsonNode dflt) {
        try {
            return json == null ? dflt : mapper.readTree(json);
        } catch (IOException e) {
            return dflt;
        }
    }
}
