package ai.spendguard.assessment.persistence;

import ai.spendguard.shared.db.RevisionLock;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * ML assessment writes that follow the revision lock protocol (03 section 7.1). Every method must run inside a transaction
 * supplied by the caller and takes the locks in the fixed order: revision, then ml_assessment (expense is touched only by the
 * decision path, after these two).
 */
@Repository
public class MlAssessmentRepository {

    public record ActiveAssessment(UUID id, String status, String riskLevel, String errorCode, UUID modelVersionId, int generation) {}

    private final JdbcClient jdbc;
    private final OutboxTaskRepository outbox;

    public MlAssessmentRepository(JdbcClient jdbc, OutboxTaskRepository outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /** Locks the active row of the revision (UPDLOCK, READCOMMITTEDLOCK). The revision lock must already be held. */
    public Optional<ActiveAssessment> lockActive(UUID tenantId, UUID revisionId) {
        return jdbc.sql("""
                        SELECT id, status, risk_level, error_code, model_version_id, generation FROM ml_assessment WITH (UPDLOCK, READCOMMITTEDLOCK)
                        WHERE tenant_id = :tenantId AND revision_id = :revisionId AND is_active = 1
                        """)
                .param("tenantId", tenantId).param("revisionId", revisionId)
                .query((rs, n) -> new ActiveAssessment(UUID.fromString(rs.getString("id")), rs.getString("status"), rs.getString("risk_level"),
                        rs.getString("error_code"), rs.getString("model_version_id") == null ? null : UUID.fromString(rs.getString("model_version_id")),
                        rs.getInt("generation")))
                .optional();
    }

    /** Initial assessment of a freshly frozen revision: PENDING row plus its outbox task (generation 0). */
    public void insertPending(UUID tenantId, UUID expenseId, UUID revisionId, UUID mlAssessmentId, UUID taskId,
                              LocalDateTime nowUtc, int maxAttempts, String correlationId) {
        insertPending(tenantId, expenseId, revisionId, mlAssessmentId, taskId, nowUtc, maxAttempts, correlationId, null);
    }

    /** Same, pinning the model version resolved at submit time (08 section 6.1). */
    public void insertPending(UUID tenantId, UUID expenseId, UUID revisionId, UUID mlAssessmentId, UUID taskId,
                              LocalDateTime nowUtc, int maxAttempts, String correlationId, UUID modelVersionId) {
        jdbc.sql("""
                        INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, model_version_id, status, is_active, generation, created_at)
                        VALUES (:id, :tenantId, :expenseId, :revisionId, :model, 'PENDING', 1, 0, :now)
                        """)
                .param("model", modelVersionId)
                .param("id", mlAssessmentId).param("tenantId", tenantId).param("expenseId", expenseId)
                .param("revisionId", revisionId).param("now", nowUtc).update();
        outbox.enqueue(taskId, tenantId, mlAssessmentId, "ML_SCORE:" + mlAssessmentId + ":0", nowUtc, maxAttempts, correlationId);
    }

    /**
     * Explicit reassessment (D14): deactivates the active row and inserts the new PENDING row + outbox task in one
     * transaction. The filtered unique index allows one active row, so the new row is inserted inactive and activated last.
     */
    public UUID reassess(UUID tenantId, UUID expenseId, UUID revisionId, UUID newId, UUID taskId, LocalDateTime nowUtc,
                         int maxAttempts, String correlationId) {
        return reassess(tenantId, expenseId, revisionId, newId, taskId, nowUtc, maxAttempts, correlationId, null);
    }

    /** Reassessment pinned to {@code modelVersionId}. */
    public UUID reassess(UUID tenantId, UUID expenseId, UUID revisionId, UUID newId, UUID taskId, LocalDateTime nowUtc,
                         int maxAttempts, String correlationId, UUID modelVersionId) {
        if (!RevisionLock.lock(jdbc, tenantId, revisionId)) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The revision was not found.");
        }
        ActiveAssessment old = lockActive(tenantId, revisionId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "No active assessment."));
        if ("PENDING".equals(old.status())) {
            throw new ApiException(ErrorCode.ML_ASSESSMENT_IN_PROGRESS, "The active assessment is still pending.");
        }
        jdbc.sql("""
                        INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, model_version_id, status, is_active, generation, created_at)
                        VALUES (:id, :tenantId, :expenseId, :revisionId, :model, 'PENDING', 0, 0, :now)
                        """)
                .param("model", modelVersionId)
                .param("id", newId).param("tenantId", tenantId).param("expenseId", expenseId)
                .param("revisionId", revisionId).param("now", nowUtc).update();
        jdbc.sql("UPDATE ml_assessment SET is_active = 0, superseded_by = :new WHERE tenant_id = :tenantId AND id = :old")
                .param("new", newId).param("tenantId", tenantId).param("old", old.id()).update();
        jdbc.sql("UPDATE ml_assessment SET is_active = 1 WHERE tenant_id = :tenantId AND id = :new")
                .param("tenantId", tenantId).param("new", newId).update();
        outbox.enqueue(taskId, tenantId, newId, "ML_SCORE:" + newId + ":0", nowUtc, maxAttempts, correlationId);
        return newId;
    }

    /**
     * Explicit retry of the active row (08 section 6.3): FAILED or UNAVAILABLE goes back to PENDING on the same row with
     * generation + 1 and a new outbox task (new idempotency key). Same lock order as reassess.
     */
    public void retry(UUID tenantId, UUID revisionId, UUID taskId, LocalDateTime nowUtc, int maxAttempts, String correlationId) {
        retry(tenantId, revisionId, null, taskId, nowUtc, maxAttempts, correlationId, null, false);
    }

    /**
     * Full D14 retry column: INSUFFICIENT_HISTORY is not retryable; a NO_ACTIVE_MODEL row (null model) pins {@code activeModelId}
     * or answers 409 NO_ACTIVE_MODEL. When {@code expectedId} is given it must be the active row. Returns the row id.
     */
    public UUID retry(UUID tenantId, UUID revisionId, UUID expectedId, UUID taskId, LocalDateTime nowUtc, int maxAttempts,
                      String correlationId, UUID activeModelId) {
        return retry(tenantId, revisionId, expectedId, taskId, nowUtc, maxAttempts, correlationId, activeModelId, true);
    }

    private UUID retry(UUID tenantId, UUID revisionId, UUID expectedId, UUID taskId, LocalDateTime nowUtc, int maxAttempts,
                       String correlationId, UUID activeModelId, boolean requirePin) {
        if (!RevisionLock.lock(jdbc, tenantId, revisionId)) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The revision was not found.");
        }
        ActiveAssessment active = lockActive(tenantId, revisionId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "No active assessment."));
        if ("PENDING".equals(active.status())) {
            throw new ApiException(ErrorCode.ML_ASSESSMENT_IN_PROGRESS, "The active assessment is still pending.");
        }
        if (expectedId != null && !expectedId.equals(active.id())) {
            throw new ApiException(ErrorCode.ML_ASSESSMENT_NOT_RETRYABLE, "Only the active assessment can be retried.");
        }
        if ("SUCCEEDED".equals(active.status())) {
            throw new ApiException(ErrorCode.ML_ASSESSMENT_NOT_RETRYABLE, "A succeeded assessment cannot be retried.");
        }
        if ("INSUFFICIENT_HISTORY".equals(active.errorCode())) {
            throw new ApiException(ErrorCode.ML_ASSESSMENT_NOT_RETRYABLE, "Insufficient history is fixed at the scoring time; reassess instead.");
        }
        UUID pin = active.modelVersionId();
        if (pin == null && requirePin) {
            if (activeModelId == null) {
                throw new ApiException(ErrorCode.NO_ACTIVE_MODEL, "There is no active model to score with.");
            }
            pin = activeModelId;
        }
        // no OUTPUT clause: ml_assessment has an UPDATE trigger (TR_ml_assessment_guard)
        jdbc.sql("""
                        UPDATE ml_assessment
                        SET status = 'PENDING', generation = generation + 1, error_code = NULL, completed_at = NULL, model_version_id = :pin
                        WHERE tenant_id = :t AND id = :id
                        """)
                .param("pin", pin).param("t", tenantId).param("id", active.id()).update();
        int generation = jdbc.sql("SELECT generation FROM ml_assessment WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", active.id()).query(Integer.class).single();
        outbox.enqueue(taskId, tenantId, active.id(), "ML_SCORE:" + active.id() + ":" + generation, nowUtc, maxAttempts, correlationId);
        return active.id();
    }

    /** Completion of an ML attempt (fenced on status PENDING). Takes the revision lock first: it waits for a running decision. */
    public boolean completeSucceeded(UUID tenantId, UUID revisionId, UUID mlAssessmentId, UUID modelVersionId,
                                     BigDecimal score, BigDecimal threshold, String riskLevel, LocalDateTime nowUtc) {
        RevisionLock.lock(jdbc, tenantId, revisionId);
        jdbc.sql("SELECT id FROM ml_assessment WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", mlAssessmentId).query(String.class).optional();
        return jdbc.sql("""
                        UPDATE ml_assessment
                        SET status = 'SUCCEEDED', model_version_id = :model, score = :score, threshold = :threshold,
                            risk_level = :risk, completed_at = :now
                        WHERE tenant_id = :t AND id = :id AND status = 'PENDING'
                        """)
                .param("model", modelVersionId).param("score", score).param("threshold", threshold)
                .param("risk", riskLevel).param("now", nowUtc).param("t", tenantId).param("id", mlAssessmentId)
                .update() == 1;
    }
}
