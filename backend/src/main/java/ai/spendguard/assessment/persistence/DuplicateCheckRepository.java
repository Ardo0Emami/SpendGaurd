package ai.spendguard.assessment.persistence;

import ai.spendguard.shared.db.Applock;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Exact-baseline duplicate lookup and its match-key applock (06 sections 11.3, 11.5, 11.6). */
@Repository
public class DuplicateCheckRepository {

    public record MatchKey(UUID tenantId, UUID employeeMembershipId, String merchantNormalized, String categoryCode,
                           LocalDate transactionDate, String currency, BigDecimal amount) {

        /** SHA-256(tenantId | employeeMembershipId | merchantNormalized | category | txDate | currency | amount@scale4). */
        public String hash() {
            String canonical = String.join("|", tenantId.toString(), employeeMembershipId.toString(), merchantNormalized,
                    categoryCode, transactionDate.toString(), currency, amount.setScale(4, RoundingMode.UNNECESSARY).toPlainString());
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public record Match(UUID expenseId, UUID revisionId) {}

    static final int LOCK_TIMEOUT_MS = 10_000;

    private final JdbcClient jdbc;

    public DuplicateCheckRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Take before the match query, inside the submission transaction. {@code false} means 503 DUPLICATE_CHECK_BUSY, nothing persisted. */
    public boolean lockKey(String matchKeyHash) {
        return Applock.tryExclusive(jdbc, "dup:" + matchKeyHash, LOCK_TIMEOUT_MS);
    }

    public List<Match> findExactMatches(MatchKey key, UUID currentExpenseId) {
        return jdbc.sql("""
                        SELECT TOP (21) e2.id AS matched_expense_id, r2.id AS matched_revision_id
                        FROM expense_revision AS r2 WITH (INDEX (IX_expense_revision_match))
                        JOIN expense AS e2
                          ON e2.tenant_id = r2.tenant_id AND e2.id = r2.expense_id
                         AND r2.revision_no = e2.last_submitted_revision_no
                        WHERE r2.tenant_id = :tenantId
                          AND r2.employee_membership_id = :employeeId
                          AND r2.transaction_date = :txDate
                          AND r2.currency = :currency
                          AND r2.amount = :amount
                          AND r2.category_code = :category
                          AND r2.merchant_normalized = :merchant COLLATE Latin1_General_100_BIN2
                          AND r2.submitted_at IS NOT NULL
                          AND r2.expense_id <> :expenseId
                        ORDER BY r2.submitted_at DESC
                        """)
                .param("tenantId", key.tenantId()).param("employeeId", key.employeeMembershipId())
                .param("txDate", key.transactionDate()).param("currency", key.currency()).param("amount", key.amount())
                .param("category", key.categoryCode()).param("merchant", key.merchantNormalized())
                .param("expenseId", currentExpenseId)
                .query((rs, n) -> new Match(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2))))
                .list();
    }
}
