package ai.spendguard.expense;

import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.time.Wire;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Tenant-scoped read access to the expense header for other modules (review, explanation). */
@Component
public class ExpenseLookup {

    public record ExpenseHeader(UUID id, UUID tenantId, UUID ownerMembershipId, UUID ownerUserId, String ownerDisplayName, String status,
                                int currentRevisionNo, Integer lastSubmittedRevisionNo, String version, LocalDateTime createdAt,
                                LocalDateTime updatedAt) {}

    private final JdbcClient jdbc;

    public ExpenseLookup(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<ExpenseHeader> find(UUID tenantId, UUID expenseId) {
        return jdbc.sql("""
                        SELECT e.id, e.tenant_id, e.employee_membership_id, m.user_id, u.display_name, e.status, e.current_revision_no,
                               e.last_submitted_revision_no, e.row_version, e.created_at, e.updated_at
                        FROM expense e
                        JOIN membership m ON m.tenant_id = e.tenant_id AND m.id = e.employee_membership_id
                        LEFT JOIN user_account u ON u.id = m.user_id
                        WHERE e.tenant_id = :t AND e.id = :id
                        """).param("t", tenantId).param("id", expenseId)
                .query((rs, i) -> new ExpenseHeader(Rows.uuid(rs, "id"), Rows.uuid(rs, "tenant_id"), Rows.uuid(rs, "employee_membership_id"),
                        Rows.uuid(rs, "user_id"), rs.getString("display_name"), rs.getString("status"), rs.getInt("current_revision_no"),
                        (Integer) rs.getObject("last_submitted_revision_no"), Rows.rowVersion(rs, "row_version"),
                        Rows.ts(rs, "created_at"), Rows.ts(rs, "updated_at")))
                .optional();
    }

    /** Id of a revision of the expense; {@code frozenOnly} hides the owner's working revision. */
    public Optional<UUID> revisionId(UUID tenantId, UUID expenseId, int revisionNo, boolean frozenOnly) {
        return jdbc.sql("SELECT id FROM expense_revision WHERE tenant_id = :t AND expense_id = :e AND revision_no = :n"
                        + (frozenOnly ? " AND submitted_at IS NOT NULL" : ""))
                .param("t", tenantId).param("e", expenseId).param("n", revisionNo).query((rs, i) -> Rows.uuid(rs, "id")).optional();
    }

    public static String ts(LocalDateTime t) {
        return Wire.ts(t);
    }
}
