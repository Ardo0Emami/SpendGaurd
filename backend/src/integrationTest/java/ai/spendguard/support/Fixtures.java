package ai.spendguard.support;

import ai.spendguard.shared.id.UuidV7IdGenerator;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Minimal valid rows for the concurrency suites, written through the restricted app login like the application would. */
public final class Fixtures {

    public record Submitted(UUID tenantId, UUID expenseId, UUID revisionId, UUID ownerMembershipId, UUID policyAssessmentId,
                            UUID duplicateAssessmentId, UUID mlAssessmentId) {}

    private final JdbcClient jdbc;
    private final UuidV7IdGenerator ids = new UuidV7IdGenerator(Clock.systemUTC());

    public Fixtures(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public static LocalDateTime nowUtc() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    public UUID id() {
        return ids.newId();
    }

    public UUID tenant() {
        UUID id = id();
        String slug = "tn-" + Long.toHexString(ThreadLocalRandom.current().nextLong() & 0xFFFFFFFFFFL);
        jdbc.sql("""
                INSERT INTO tenant (id, slug, display_name, status, default_currency, time_zone, status_changed_at)
                VALUES (:id, :slug, 'Test tenant', 'ACTIVE', 'CAD', 'America/Toronto', :now)
                """).param("id", id).param("slug", slug).param("now", nowUtc()).update();
        jdbc.sql("INSERT INTO employee_role (tenant_id, code, display_name, sort_order) VALUES (:t, 'STAFF', N'Staff', 1)")
                .param("t", id).update();
        jdbc.sql("INSERT INTO expense_category (tenant_id, code, display_name, sort_order) VALUES (:t, 'HOTEL', N'Hotel', 1)")
                .param("t", id).update();
        return id;
    }

    public UUID user(String emailPrefix) {
        UUID id = id();
        String email = emailPrefix + "-" + id + "@example.test";
        jdbc.sql("""
                INSERT INTO user_account (id, email, email_normalized, display_name, password_hash, password_changed_at)
                VALUES (:id, :email, :email, N'Synthetic user', 'x', :now)
                """).param("id", id).param("email", email).param("now", nowUtc()).update();
        return id;
    }

    public UUID membership(UUID tenantId, UUID userId) {
        UUID id = id();
        jdbc.sql("""
                INSERT INTO membership (id, tenant_id, user_id, employee_role_code, status)
                VALUES (:id, :t, :u, 'STAFF', 'ACTIVE')
                """).param("id", id).param("t", tenantId).param("u", userId).update();
        return id;
    }

    /** A SUBMITTED expense with one frozen revision, its policy and duplicate assessments and a PENDING ML assessment. */
    public Submitted submittedExpense(UUID tenantId, UUID ownerMembershipId, String merchantNormalized, LocalDate txDate,
                                      BigDecimal amount, String duplicateStatus) {
        UUID expenseId = id();
        UUID revisionId = id();
        LocalDateTime now = nowUtc();
        jdbc.sql("""
                INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no,
                                     last_submitted_revision_no, last_submitted_at)
                VALUES (:id, :t, :owner, 'SUBMITTED', 1, 1, :now)
                """).param("id", expenseId).param("t", tenantId).param("owner", ownerMembershipId).param("now", now).update();
        jdbc.sql("""
                INSERT INTO expense_revision (id, tenant_id, expense_id, employee_membership_id, revision_no, transaction_date,
                    category_code, merchant, merchant_normalized, amount, currency, country, description, employee_role_code,
                    submitted_at)
                VALUES (:id, :t, :e, :owner, 1, :d, 'HOTEL', :m, :m, :amount, 'CAD', 'CA', N'synthetic', 'STAFF', :now)
                """).param("id", revisionId).param("t", tenantId).param("e", expenseId).param("owner", ownerMembershipId)
                .param("d", txDate).param("m", merchantNormalized).param("amount", amount).param("now", now).update();
        UUID policyAssessmentId = id();
        jdbc.sql("""
                INSERT INTO policy_assessment (id, tenant_id, expense_id, revision_id, revision_no, overall_result, incomplete,
                    reasons_json, context_json, input_hash, result_hash, engine_version, evaluated_at)
                VALUES (:id, :t, :e, :r, 1, 'COMPLIANT', 0, '[]', '{}', :h, :h, 'test', :now)
                """).param("id", policyAssessmentId).param("t", tenantId).param("e", expenseId).param("r", revisionId)
                .param("h", "0".repeat(64)).param("now", now).update();
        UUID duplicateAssessmentId = id();
        jdbc.sql("""
                INSERT INTO duplicate_assessment (id, tenant_id, expense_id, revision_id, status, match_count,
                    normalization_version, match_key_hash, evaluated_at)
                VALUES (:id, :t, :e, :r, :status, :count, 1, :h, :now)
                """).param("id", duplicateAssessmentId).param("t", tenantId).param("e", expenseId).param("r", revisionId)
                .param("status", duplicateStatus).param("count", "NO_MATCH".equals(duplicateStatus) ? 0 : 1)
                .param("h", "1".repeat(64)).param("now", now).update();
        UUID mlId = id();
        jdbc.sql("""
                INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, status, is_active, generation, created_at)
                VALUES (:id, :t, :e, :r, 'PENDING', 1, 0, :now)
                """).param("id", mlId).param("t", tenantId).param("e", expenseId).param("r", revisionId).param("now", now).update();
        return new Submitted(tenantId, expenseId, revisionId, ownerMembershipId, policyAssessmentId, duplicateAssessmentId, mlId);
    }

    public UUID activeModel() {
        UUID id = id();
        String sha = Long.toHexString(ThreadLocalRandom.current().nextLong()) + "0".repeat(48);
        sha = (sha + "a".repeat(64)).substring(0, 64);
        jdbc.sql("""
                INSERT INTO model_version (id, version, algorithm, sha256, artifact_uri, feature_schema_version, threshold,
                                           metadata_json, status, registered_at)
                VALUES (:id, :v, 'iforest', :sha, 'models/x', 'fs-1', 0.5, '{}', 'REGISTERED', :now)
                """).param("id", id).param("v", "m-" + id).param("sha", sha.toLowerCase()).param("now", nowUtc()).update();
        return id;
    }

    public byte[] expenseRowVersion(UUID tenantId, UUID expenseId) {
        return jdbc.sql("SELECT row_version FROM expense WHERE tenant_id = :t AND id = :id")
                .param("t", tenantId).param("id", expenseId).query(byte[].class).single();
    }
}
