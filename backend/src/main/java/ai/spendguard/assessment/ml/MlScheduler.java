package ai.spendguard.assessment.ml;

import ai.spendguard.assessment.MlAssessmentScheduler;
import ai.spendguard.assessment.persistence.MlAssessmentRepository;
import ai.spendguard.modelregistry.ModelRegistryService;
import ai.spendguard.modelregistry.ModelVersionView;
import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.CorrelationIdFilter;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Submit-time scheduling (08 section 6.1): runs inside the caller's submit transaction, no external IO. */
@Service
class MlScheduler implements MlAssessmentScheduler {

    private final ModelRegistryService models;
    private final MlAssessmentRepository assessments;
    private final JdbcClient jdbc;
    private final IdGenerator ids;
    private final Clock clock;
    private final SpendGuardProperties props;

    MlScheduler(ModelRegistryService models, MlAssessmentRepository assessments, JdbcClient jdbc, IdGenerator ids, Clock clock,
                SpendGuardProperties props) {
        this.models = models;
        this.assessments = assessments;
        this.jdbc = jdbc;
        this.ids = ids;
        this.clock = clock;
        this.props = props;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID scheduleInitial(UUID tenantId, UUID expenseId, UUID revisionId) {
        UUID id = ids.newId();
        LocalDateTime now = Wire.utc(clock);
        Optional<ModelVersionView> active = models.active();
        if (active.isEmpty()) {
            jdbc.sql("""
                            INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, model_version_id, status, is_active,
                                                       generation, error_code, created_at, completed_at)
                            VALUES (:id, :t, :e, :r, NULL, 'UNAVAILABLE', 1, 0, 'NO_ACTIVE_MODEL', :now, :now)
                            """)
                    .param("id", id).param("t", tenantId).param("e", expenseId).param("r", revisionId).param("now", now).update();
            return id;
        }
        assessments.insertPending(tenantId, expenseId, revisionId, id, ids.newId(), now, props.outbox().maxAttempts(),
                MDC.get(CorrelationIdFilter.MDC_KEY), active.get().id());
        return id;
    }
}
