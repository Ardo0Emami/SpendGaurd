package ai.spendguard.shared.fault;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Named fault points inside the financial commands (07 section 9.3). Production binds {@link NoFaults}; the integration tests
 * bind an armed implementation that throws at the named point, proving that a failure leaves neither state nor audit behind.
 */
public interface FaultInjector {

    String AFTER_STATE_UPDATE = "AFTER_STATE_UPDATE";
    String AFTER_ASSESSMENT_INSERT = "AFTER_ASSESSMENT_INSERT";
    String AFTER_DECISION_INSERT = "AFTER_DECISION_INSERT";
    String AFTER_AUDIT_INSERT = "AFTER_AUDIT_INSERT";
    String BEFORE_COMMIT = "BEFORE_COMMIT";

    void hit(String point);

    /** Fires {@link #BEFORE_COMMIT} from the current transaction's beforeCommit hook. */
    default void armBeforeCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                hit(BEFORE_COMMIT);
            }
        });
    }
}
