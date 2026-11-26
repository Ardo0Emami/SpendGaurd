package ai.spendguard.support;

import ai.spendguard.assessment.MlAssessmentQuery;
import ai.spendguard.assessment.MlAssessmentQuery.MlAssessmentView;
import ai.spendguard.assessment.MlAssessmentScheduler;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Test stand-in for the ML orchestration ports until the real implementations exist: the scheduler only inserts a PENDING
 * ml_assessment row (no outbox, no scoring) and the query reads the active row. Tests simulate the worker with {@link MlSim}.
 * Both beans back off as soon as a real implementation is on the classpath.
 */
@TestConfiguration
public class TestMlPorts {

    @Bean
    @ConditionalOnMissingBean(MlAssessmentScheduler.class)
    MlAssessmentScheduler testMlScheduler(JdbcClient jdbc, IdGenerator ids, Clock clock) {
        return (tenantId, expenseId, revisionId) -> {
            UUID id = ids.newId();
            jdbc.sql("""
                            INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, status, is_active, generation, created_at)
                            VALUES (:id, :t, :e, :r, 'PENDING', 1, 0, :now)
                            """).param("id", id).param("t", tenantId).param("e", expenseId).param("r", revisionId).param("now", Wire.utc(clock)).update();
            return id;
        };
    }

    @Bean
    @ConditionalOnMissingBean(MlAssessmentQuery.class)
    MlAssessmentQuery testMlQuery(JdbcClient jdbc) {
        return new MlAssessmentQuery() {
            @Override
            public Optional<MlAssessmentView> activeForRevision(UUID tenantId, UUID revisionId) {
                return read(tenantId, revisionId, "");
            }

            @Override
            public Optional<MlAssessmentView> activeForRevisionLocked(UUID tenantId, UUID revisionId) {
                return read(tenantId, revisionId, "WITH (UPDLOCK, READCOMMITTEDLOCK)");
            }

            private Optional<MlAssessmentView> read(UUID tenantId, UUID revisionId, String hint) {
                return jdbc.sql("""
                                SELECT m.id, m.revision_id, m.status, m.risk_level, m.score, m.threshold, v.version, m.error_code, m.generation, m.completed_at
                                FROM ml_assessment m %s LEFT JOIN model_version v ON v.id = m.model_version_id
                                WHERE m.tenant_id = :t AND m.revision_id = :r AND m.is_active = 1
                                """.formatted(hint)).param("t", tenantId).param("r", revisionId)
                        .query((rs, i) -> new MlAssessmentView(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("revision_id")),
                                rs.getString("status"), rs.getString("risk_level"), rs.getBigDecimal("score"), rs.getBigDecimal("threshold"),
                                rs.getString("version"), rs.getString("error_code"), false, rs.getInt("generation"),
                                rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toLocalDateTime().toInstant(ZoneOffset.UTC)))
                        .optional();
            }
        };
    }
}
