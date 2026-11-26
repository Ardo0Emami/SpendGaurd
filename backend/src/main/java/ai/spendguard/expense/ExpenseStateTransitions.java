package ai.spendguard.expense;

import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The only path that moves a SUBMITTED expense to a decided state (Doc/07 T4-T6). Called by the review decision service inside
 * its transaction after the revision lock; the update is conditional on the rowversion and the status (final race guard).
 */
@Component
public class ExpenseStateTransitions {

    private final JdbcClient jdbc;

    public ExpenseStateTransitions(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @throws ApiException STALE_VERSION when the conditional update matched no row */
    public void applyDecision(UUID tenantId, UUID expenseId, String expectedVersion, String newStatus, LocalDateTime now) {
        boolean terminal = !newStatus.equals("NEEDS_CLARIFICATION");
        byte[] rv = Rows.decodeRowVersion(expectedVersion);
        int rows = jdbc.sql("""
                        UPDATE expense SET status = :status, finalized_at = CASE WHEN :terminal = 1 THEN :now ELSE NULL END, updated_at = :now
                        WHERE tenant_id = :t AND id = :id AND row_version = :rv AND status = 'SUBMITTED'
                        """).param("status", newStatus).param("terminal", terminal ? 1 : 0).param("now", now).param("t", tenantId)
                .param("id", expenseId).param("rv", rv).update();
        if (rows == 0) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The expected version is no longer current.");
        }
    }
}
