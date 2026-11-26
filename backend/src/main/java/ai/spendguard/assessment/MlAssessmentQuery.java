package ai.spendguard.assessment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Read port over ML assessments used by review (acknowledgements, evidenceToken), explanation and
 * workflow history. Implemented by assessment.ml. Callers that need the D1 guarantee must hold the
 * revision lock (shared.db.RevisionLock) before calling {@link #activeForRevisionLocked}.
 */
public interface MlAssessmentQuery {

    /** The single active ml_assessment of the revision (D14), plain read. */
    Optional<MlAssessmentView> activeForRevision(UUID tenantId, UUID revisionId);

    /** Same, but reads with UPDLOCK, READCOMMITTEDLOCK; caller holds the revision lock (lock order D1). */
    Optional<MlAssessmentView> activeForRevisionLocked(UUID tenantId, UUID revisionId);

    record MlAssessmentView(
            UUID id,
            UUID revisionId,
            String status,          // PENDING | SUCCEEDED | FAILED | UNAVAILABLE
            String riskLevel,       // LOW | ELEVATED | null
            BigDecimal score,       // null unless SUCCEEDED
            BigDecimal threshold,   // null unless SUCCEEDED
            String modelVersion,    // null when no model (NO_ACTIVE_MODEL)
            String errorCode,
            boolean qualified,
            int generation,
            Instant completedAt) {
    }
}
