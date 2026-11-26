package ai.spendguard.assessment.ml;

import ai.spendguard.assessment.MlAssessmentQuery;
import ai.spendguard.shared.db.Rows;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class MlAssessmentQueryImpl implements MlAssessmentQuery {

    private static final String SQL = """
            SELECT a.id, a.revision_id, a.status, a.risk_level, a.score, a.threshold, mv.version AS model_version, a.error_code,
                   CASE WHEN a.qualifiers_json IS NOT NULL AND a.qualifiers_json <> '[]' THEN 1 ELSE 0 END AS qualified,
                   a.generation, a.completed_at
            FROM ml_assessment a %s LEFT JOIN model_version mv ON mv.id = a.model_version_id
            WHERE a.tenant_id = :t AND a.revision_id = :r AND a.is_active = 1
            """;

    private final JdbcClient jdbc;

    MlAssessmentQueryImpl(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<MlAssessmentView> activeForRevision(UUID tenantId, UUID revisionId) {
        return read(SQL.formatted(""), tenantId, revisionId);
    }

    @Override
    public Optional<MlAssessmentView> activeForRevisionLocked(UUID tenantId, UUID revisionId) {
        return read(SQL.formatted("WITH (UPDLOCK, READCOMMITTEDLOCK)"), tenantId, revisionId);
    }

    private Optional<MlAssessmentView> read(String sql, UUID tenantId, UUID revisionId) {
        return jdbc.sql(sql).param("t", tenantId).param("r", revisionId)
                .query((rs, n) -> new MlAssessmentView(Rows.uuid(rs, "id"), Rows.uuid(rs, "revision_id"), rs.getString("status"),
                        rs.getString("risk_level"), rs.getBigDecimal("score"), rs.getBigDecimal("threshold"),
                        rs.getString("model_version"), rs.getString("error_code"), rs.getInt("qualified") == 1,
                        rs.getInt("generation"), Rows.ts(rs, "completed_at") == null ? null
                                : Rows.ts(rs, "completed_at").toInstant(java.time.ZoneOffset.UTC)))
                .optional();
    }
}
