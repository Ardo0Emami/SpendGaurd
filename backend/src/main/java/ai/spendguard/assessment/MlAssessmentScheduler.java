package ai.spendguard.assessment;

import java.util.UUID;

/**
 * Public port of the assessment module used by the expense submit transaction (Doc/03 §7, Doc/08 §6.1).
 * Implemented by the ML orchestration (assessment.ml). Must be called inside the caller's open
 * submit transaction: it inserts the PENDING ml_assessment (or UNAVAILABLE NO_ACTIVE_MODEL) and the
 * outbox task in that same transaction. No external IO.
 */
public interface MlAssessmentScheduler {

    /** @return the id of the created ml_assessment row for the frozen revision. */
    UUID scheduleInitial(UUID tenantId, UUID expenseId, UUID revisionId);
}
