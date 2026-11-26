package ai.spendguard.explanation;

import ai.spendguard.assessment.MlAssessmentQuery;
import ai.spendguard.assessment.MlAssessmentQuery.MlAssessmentView;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Stands in for the assessment.ml implementation of the read port: reads ml_assessment directly. Yields to the real bean once it exists. */
@TestConfiguration
class MlAssessmentTestConfig {

    @Bean
    @ConditionalOnMissingBean(MlAssessmentQuery.class)
    MlAssessmentQuery mlAssessmentQueryForTests(JdbcClient jdbc) {
        return new MlAssessmentQuery() {
            @Override
            public Optional<MlAssessmentView> activeForRevision(UUID tenantId, UUID revisionId) {
                return jdbc.sql("""
                        SELECT a.id, a.revision_id, a.status, a.risk_level, a.score, a.threshold, m.version, a.error_code, a.generation, a.completed_at
                        FROM ml_assessment a LEFT JOIN model_version m ON m.id = a.model_version_id
                        WHERE a.tenant_id = :t AND a.revision_id = :r AND a.is_active = 1""").param("t", tenantId).param("r", revisionId)
                        .query((rs, i) -> new MlAssessmentView(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                                rs.getBigDecimal(5), rs.getBigDecimal(6), rs.getString(7), rs.getString(8), false, rs.getInt(9),
                                rs.getTimestamp(10) == null ? null : rs.getTimestamp(10).toLocalDateTime().toInstant(ZoneOffset.UTC)))
                        .optional();
            }

            @Override
            public Optional<MlAssessmentView> activeForRevisionLocked(UUID tenantId, UUID revisionId) {
                return activeForRevision(tenantId, revisionId);
            }
        };
    }
}
