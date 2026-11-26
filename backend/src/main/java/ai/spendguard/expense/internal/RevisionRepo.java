package ai.spendguard.expense.internal;

import ai.spendguard.shared.db.Rows;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** expense_revision access: the open (working) revision, frozen revisions and the freeze statement. */
@Repository
class RevisionRepo {

    /** The user-editable fields of a revision. */
    record Fields(LocalDate date, String category, String merchant, String merchantNorm, BigDecimal amount, String currency,
                  String country, String description, String receiptRef) {}

    record Rev(UUID id, int no, Fields f, LocalDateTime submittedAt, String clarificationResponse, Boolean materialChange,
               String changedFieldsJson, UUID orgUnitId, String employeeRole) {
        boolean frozen() {
            return submittedAt != null;
        }
    }

    private static final String COLS = """
            id, revision_no, transaction_date, category_code, merchant, merchant_normalized, amount, currency, country, description,
            receipt_ref, submitted_at, clarification_response, material_change, changed_fields_json, org_unit_id, employee_role_code""";

    private final JdbcClient jdbc;

    RevisionRepo(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static Rev map(java.sql.ResultSet rs) throws java.sql.SQLException {
        String ccy = rs.getString("currency");
        String country = rs.getString("country");
        Fields f = new Fields(rs.getObject("transaction_date", LocalDate.class), rs.getString("category_code"), rs.getString("merchant"),
                rs.getString("merchant_normalized"), rs.getBigDecimal("amount"), ccy == null ? null : ccy.trim(),
                country == null ? null : country.trim(), rs.getString("description"), rs.getString("receipt_ref"));
        return new Rev(Rows.uuid(rs, "id"), rs.getInt("revision_no"), f, Rows.ts(rs, "submitted_at"), rs.getString("clarification_response"),
                (Boolean) rs.getObject("material_change"), rs.getString("changed_fields_json"), Rows.uuid(rs, "org_unit_id"),
                rs.getString("employee_role_code"));
    }

    Optional<Rev> open(UUID tenantId, UUID expenseId) {
        return jdbc.sql("SELECT " + COLS + " FROM expense_revision WHERE tenant_id = :t AND expense_id = :e AND submitted_at IS NULL")
                .param("t", tenantId).param("e", expenseId).query((rs, i) -> map(rs)).optional();
    }

    Optional<Rev> byNo(UUID tenantId, UUID expenseId, int no) {
        return jdbc.sql("SELECT " + COLS + " FROM expense_revision WHERE tenant_id = :t AND expense_id = :e AND revision_no = :n")
                .param("t", tenantId).param("e", expenseId).param("n", no).query((rs, i) -> map(rs)).optional();
    }

    List<Rev> all(UUID tenantId, UUID expenseId) {
        return jdbc.sql("SELECT " + COLS + " FROM expense_revision WHERE tenant_id = :t AND expense_id = :e ORDER BY revision_no")
                .param("t", tenantId).param("e", expenseId).query((rs, i) -> map(rs)).list();
    }

    void insert(UUID id, UUID tenantId, UUID expenseId, UUID membershipId, int no, Fields f, LocalDateTime now) {
        jdbc.sql("""
                        INSERT INTO expense_revision (id, tenant_id, expense_id, employee_membership_id, revision_no, transaction_date, category_code,
                            merchant, merchant_normalized, amount, currency, country, description, receipt_ref, created_at, updated_at)
                        VALUES (:id, :t, :e, :m, :no, :d, :c, :mer, :mn, :a, :cur, :co, :desc, :rr, :now, :now)
                        """).param("id", id).param("t", tenantId).param("e", expenseId).param("m", membershipId).param("no", no)
                .param("d", f.date()).param("c", f.category()).param("mer", f.merchant()).param("mn", f.merchantNorm()).param("a", f.amount())
                .param("cur", f.currency()).param("co", f.country()).param("desc", f.description()).param("rr", f.receiptRef())
                .param("now", now).update();
    }

    void updateDraft(UUID tenantId, UUID revisionId, Fields f, LocalDateTime now) {
        jdbc.sql("""
                        UPDATE expense_revision SET transaction_date = :d, category_code = :c, merchant = :mer, merchant_normalized = :mn,
                            amount = :a, currency = :cur, country = :co, description = :desc, receipt_ref = :rr, updated_at = :now
                        WHERE tenant_id = :t AND id = :id AND submitted_at IS NULL
                        """).param("d", f.date()).param("c", f.category()).param("mer", f.merchant()).param("mn", f.merchantNorm())
                .param("a", f.amount()).param("cur", f.currency()).param("co", f.country()).param("desc", f.description())
                .param("rr", f.receiptRef()).param("now", now).param("t", tenantId).param("id", revisionId).update();
    }

    /** @return false when the revision was no longer open (a concurrent submission won). */
    boolean freeze(UUID tenantId, UUID revisionId, String merchantNorm, UUID orgUnitId, String role, String clarification,
                   Boolean material, String changedJson, LocalDateTime now) {
        return jdbc.sql("""
                        UPDATE expense_revision SET merchant_normalized = :mn, org_unit_id = :ou, employee_role_code = :role,
                            clarification_response = :cr, material_change = :mc, changed_fields_json = :cj, submitted_at = :now, updated_at = :now
                        WHERE tenant_id = :t AND id = :id AND submitted_at IS NULL
                        """).param("mn", merchantNorm).param("ou", orgUnitId).param("role", role).param("cr", clarification)
                .param("mc", material).param("cj", changedJson).param("now", now).param("t", tenantId).param("id", revisionId).update() == 1;
    }
}
