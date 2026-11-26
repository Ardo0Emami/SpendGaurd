package ai.spendguard.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import ai.spendguard.support.Fixtures;
import ai.spendguard.support.SqlServerSupport;
import ai.spendguard.support.TestDatabase;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** All migrations apply on a clean database created by the real bootstrap script; immutability and grants hold (04 sections 4-6). */
class MigrationIT {

    /** Every table of the 04 immutability matrix plus Spring Session and Flyway: a new table without an entry fails here. */
    private static final Set<String> EXPECTED_TABLES = Set.of(
            "currency", "country", "tenant", "user_account", "org_unit", "employee_role", "expense_category", "membership",
            "membership_invitation", "platform_reset_token", "membership_role", "policy", "policy_version", "policy_rule",
            "expense", "expense_revision", "policy_assessment", "policy_assessment_policy_version",
            "policy_assessment_rule_result", "duplicate_assessment", "duplicate_match", "model_version", "ml_assessment",
            "ml_inference_attempt", "review_decision", "review_feedback", "explanation", "audit_event", "outbox_task",
            "idempotency_record", "login_attempt", "password_history", "SPRING_SESSION", "SPRING_SESSION_ATTRIBUTES", "flyway_schema_history");

    static TestDatabase db;
    static Fixtures fx;

    @BeforeAll
    static void migrate() {
        db = TestDatabase.migrated("sg_migration");
        fx = new Fixtures(db.jdbc);
        db.assertRcsiOn();
    }

    /** Error number of the first SQLException in the cause chain. */
    static int sqlError(Callable<?> action) {
        Throwable t = catchThrowable(action::call);
        assertThat(t).as("expected a SQL error").isNotNull();
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof SQLException e) {
                return e.getErrorCode();
            }
        }
        throw new AssertionError("no SQLException in chain", t);
    }

    @Test
    void allMigrationsApplyAndValidate() {
        assertThat(db.count("SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1 AND version IS NOT NULL")).isEqualTo(13);
        // re-running is a validated no-op; clean stays disabled
        Flyway flyway = Flyway.configure()
                .dataSource(SqlServerSupport.jdbcUrl(db.name), "spendguard_owner", TestDatabase.OWNER_PASSWORD)
                .locations("classpath:db/migration").cleanDisabled(true).load();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        flyway.validate();
        assertThat(catchThrowable(flyway::clean)).isNotNull();
    }

    @Test
    void exactlyTheDesignedTablesExist() {
        List<String> tables = db.jdbc.sql("SELECT name FROM sys.tables").query(String.class).list();
        assertThat(tables).containsExactlyInAnyOrderElementsOf(EXPECTED_TABLES);
    }

    @Test
    void referenceDataIsSeeded() {
        assertThat(db.count("SELECT COUNT(*) FROM country")).isEqualTo(249);
        assertThat(db.count("SELECT COUNT(*) FROM currency WHERE code IN ('CAD','USD','EUR','GBP','AUD','CHF','INR','JPY','BHD')")).isEqualTo(9);
        assertThat(db.count("SELECT minor_units FROM currency WHERE code = 'JPY'")).isZero();
        assertThat(db.count("SELECT minor_units FROM currency WHERE code = 'BHD'")).isEqualTo(3);
    }

    @Test
    void filteredUniqueIndexesAndChecksExist() {
        Set<String> uniqueFiltered = Set.copyOf(db.jdbc.sql(
                "SELECT name FROM sys.indexes WHERE is_unique = 1 AND has_filter = 1").query(String.class).list());
        assertThat(uniqueFiltered).contains("UX_ml_assessment_active", "UX_model_version_one_active",
                "UX_policy_version_effective", "UX_policy_version_one_draft", "UX_expense_revision_one_open",
                "UX_membership_tenant_user", "UX_membership_invitation_open", "UX_review_feedback_policy",
                "UX_review_feedback_duplicate", "UX_review_feedback_ml", "UX_org_unit_root_name", "UX_org_unit_child_name");
        assertThat(db.jdbc.sql("SELECT name FROM sys.check_constraints").query(String.class).list()).contains(
                "CK_expense_revision_frozen", "CK_ml_assessment_success", "CK_policy_assessment_flags", "CK_expense_draft",
                "CK_review_decision_reason", "CK_pa_rule_result_excess", "CK_tenant_slug", "CK_outbox_attempts");
        assertThat(db.count("SELECT COUNT(*) FROM sys.indexes WHERE name = 'IX_outbox_due' AND has_filter = 1")).isEqualTo(1);
    }

    @Test
    void auditEventIsDeniedToTheAppLoginAndGuardedByATriggerForEveryoneElse() {
        UUID id = fx.id();
        db.jdbc.sql("""
                INSERT INTO audit_event (id, actor_type, resource_type, resource_id, action, outcome, correlation_id, occurred_at)
                VALUES (:id, 'SYSTEM', 'TENANT', :id, 'TEST', 'SUCCESS', 'corr-12345678', :now)
                """).param("id", id).param("now", Fixtures.nowUtc()).update(); // INSERT is allowed

        assertThat(sqlError(() -> db.jdbc.sql("UPDATE audit_event SET action = 'X' WHERE id = :id").param("id", id).update()))
                .as("UPDATE denied to spendguard_app").isEqualTo(229);
        assertThat(sqlError(() -> db.jdbc.sql("DELETE FROM audit_event WHERE id = :id").param("id", id).update()))
                .as("DELETE denied to spendguard_app").isEqualTo(229);

        // even the owner cannot rewrite history through DML: the INSTEAD OF trigger throws
        JdbcClient owner = JdbcClient.create(TestDatabase.ownerPool(db.name));
        assertThat(sqlError(() -> owner.sql("UPDATE audit_event SET action = 'X' WHERE id = :id").param("id", id).update())).isEqualTo(51001);
        assertThat(sqlError(() -> owner.sql("DELETE FROM audit_event WHERE id = :id").param("id", id).update())).isEqualTo(51001);
    }

    @Test
    void appendOnlyReferenceAndNeverDeletedTablesAreDeniedToTheAppLogin() {
        for (String table : List.of("policy_assessment", "duplicate_assessment", "ml_inference_attempt", "review_decision",
                "review_feedback", "explanation", "policy_assessment_rule_result", "duplicate_match",
                "policy_assessment_policy_version")) {
            assertThat(sqlError(() -> db.jdbc.sql("UPDATE " + table + " SET tenant_id = tenant_id WHERE 1 = 0").update()))
                    .as("UPDATE on " + table).isEqualTo(229);
            assertThat(sqlError(() -> db.jdbc.sql("DELETE FROM " + table + " WHERE 1 = 0").update()))
                    .as("DELETE on " + table).isEqualTo(229);
        }
        assertThat(sqlError(() -> db.jdbc.sql("UPDATE currency SET name = N'x' WHERE 1 = 0").update())).isEqualTo(229);
        assertThat(sqlError(() -> db.jdbc.sql("INSERT INTO country (code, name) VALUES ('ZZ', N'x')").update())).isEqualTo(229);
        for (String table : List.of("tenant", "user_account", "membership", "expense", "expense_revision", "ml_assessment",
                "model_version", "org_unit", "policy", "expense_category", "employee_role")) {
            assertThat(sqlError(() -> db.jdbc.sql("DELETE FROM " + table + " WHERE 1 = 0").update()))
                    .as("DELETE on " + table).isEqualTo(229);
        }
        // operational tables keep full DML
        assertThat(db.jdbc.sql("DELETE FROM outbox_task WHERE 1 = 0").update()).isZero();
        assertThat(db.jdbc.sql("DELETE FROM SPRING_SESSION WHERE 1 = 0").update()).isZero();
        // the app login has no DDL
        assertThat(sqlError(() -> db.jdbc.sql("CREATE TABLE app_must_not_create (x INT)").update())).isEqualTo(262);
    }

    @Test
    void readOnlyLoginCannotReadCredentialHashes() {
        JdbcClient ro = JdbcClient.create(TestDatabase.pool(db.name, "spendguard_readonly", TestDatabase.RO_PASSWORD, 2));
        assertThat(ro.sql("SELECT COUNT(*) FROM tenant").query(Integer.class).single()).isGreaterThanOrEqualTo(0);
        assertThat(sqlError(() -> ro.sql("SELECT password_hash FROM user_account").query(String.class).list())).isEqualTo(230);
        assertThat(sqlError(() -> ro.sql("DELETE FROM tenant WHERE 1 = 0").update())).isEqualTo(229);
    }

    @Test
    void compositeTenantForeignKeysRejectCrossTenantReferences() {
        UUID tenantA = fx.tenant();
        UUID tenantB = fx.tenant();
        UUID membershipOfB = fx.membership(tenantB, fx.user("b"));
        // expense in tenant A owned by a membership of tenant B (AC-01.2)
        assertThat(sqlError(() -> db.jdbc.sql("""
                INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no)
                VALUES (:id, :t, :m, 'DRAFT', 1)
                """).param("id", fx.id()).param("t", tenantA).param("m", membershipOfB).update())).isEqualTo(547);
    }

    @Test
    void frozenRevisionTerminalExpenseAndAssessmentsAreImmutable() {
        UUID tenant = fx.tenant();
        UUID owner = fx.membership(tenant, fx.user("o"));
        Fixtures.Submitted s = fx.submittedExpense(tenant, owner, "hilton toronto", LocalDate.of(2026, 11, 20), new BigDecimal("120.00"), "NO_MATCH");

        assertThat(sqlError(() -> db.jdbc.sql("UPDATE expense_revision SET merchant = N'x' WHERE id = :id").param("id", s.revisionId()).update()))
                .as("frozen revision").isEqualTo(51010);
        assertThat(sqlError(() -> db.jdbc.sql("DELETE FROM expense_revision WHERE id = :id").param("id", s.revisionId()).update()))
                .isEqualTo(229);
        assertThat(sqlError(() -> db.jdbc.sql("UPDATE policy_assessment SET engine_version = 'x' WHERE id = :id")
                .param("id", s.policyAssessmentId()).update())).isEqualTo(229);

        // a second active ML assessment for the same revision violates UX_ml_assessment_active (D14)
        assertThat(sqlError(() -> db.jdbc.sql("""
                INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, status, is_active, generation, created_at)
                VALUES (:id, :t, :e, :r, 'PENDING', 1, 0, :now)
                """).param("id", fx.id()).param("t", tenant).param("e", s.expenseId()).param("r", s.revisionId())
                .param("now", Fixtures.nowUtc()).update())).isEqualTo(2601);

        // a terminal expense cannot change any more
        byte[] rv = fx.expenseRowVersion(tenant, s.expenseId());
        db.jdbc.sql("UPDATE expense SET status = 'APPROVED', finalized_at = :now WHERE id = :id AND row_version = :rv")
                .param("now", Fixtures.nowUtc()).param("id", s.expenseId()).param("rv", rv).update();
        assertThat(sqlError(() -> db.jdbc.sql("UPDATE expense SET status = 'REJECTED' WHERE id = :id").param("id", s.expenseId()).update()))
                .isEqualTo(51020);
    }

    @Test
    void selfReviewIsRejectedByTheDatabaseToo() {
        UUID tenant = fx.tenant();
        UUID owner = fx.membership(tenant, fx.user("self"));
        Fixtures.Submitted s = fx.submittedExpense(tenant, owner, "self shop", LocalDate.of(2026, 11, 20), new BigDecimal("10.00"), "NO_MATCH");
        assertThat(sqlError(() -> db.jdbc.sql("""
                INSERT INTO review_decision (id, tenant_id, expense_id, revision_id, revision_no, decision, reason,
                    required_signals_json, acknowledged_signals_json, observed_evidence_json, policy_assessment_id,
                    duplicate_assessment_id, reviewer_membership_id, decided_at)
                VALUES (:id, :t, :e, :r, 1, 'APPROVE', N'ok', '[]', '[]', '{}', :p, :d, :reviewer, :now)
                """).param("id", fx.id()).param("t", tenant).param("e", s.expenseId()).param("r", s.revisionId())
                .param("p", s.policyAssessmentId()).param("d", s.duplicateAssessmentId()).param("reviewer", owner)
                .param("now", Fixtures.nowUtc()).update())).isEqualTo(51060);
    }

    @Test
    void policyVersionPublishRulesAndImmutability() {
        UUID tenant = fx.tenant();
        UUID user = fx.user("admin");
        UUID policy = fx.id();
        db.jdbc.sql("INSERT INTO policy (id, tenant_id, name, created_by_user_id) VALUES (:id, :t, N'Travel', :u)")
                .param("id", policy).param("t", tenant).param("u", user).update();
        UUID v1 = fx.id();
        db.jdbc.sql("INSERT INTO policy_version (id, tenant_id, policy_id, version_no, status, created_by_user_id) VALUES (:id, :t, :p, 1, 'DRAFT', :u)")
                .param("id", v1).param("t", tenant).param("p", policy).param("u", user).update();
        // publishing without a rule is rejected by the trigger
        assertThat(sqlError(() -> publish(v1, user))).isEqualTo(51032);
        db.jdbc.sql("""
                INSERT INTO policy_rule (id, tenant_id, policy_version_id, sort_order, category_code, limit_amount, limit_currency)
                VALUES (:id, :t, :v, 1, 'HOTEL', 350, 'CAD')
                """).param("id", fx.id()).param("t", tenant).param("v", v1).update();
        // identical scope + currency in one version is rejected (NULLs compare equal)
        assertThat(sqlError(() -> db.jdbc.sql("""
                INSERT INTO policy_rule (id, tenant_id, policy_version_id, sort_order, category_code, limit_amount, limit_currency)
                VALUES (:id, :t, :v, 2, 'HOTEL', 400, 'CAD')
                """).param("id", fx.id()).param("t", tenant).param("v", v1).update())).isEqualTo(2627);
        publish(v1, user);
        // published version and its rules are immutable
        assertThat(sqlError(() -> db.jdbc.sql("UPDATE policy_version SET change_note = N'x' WHERE id = :id").param("id", v1).update()))
                .isEqualTo(51030);
        assertThat(sqlError(() -> db.jdbc.sql("UPDATE policy_rule SET limit_amount = 1 WHERE policy_version_id = :v").param("v", v1).update()))
                .isEqualTo(51033);
        // the FK from the (undeletable) rules stops the delete first; either way it cannot succeed
        assertThat(sqlError(() -> db.jdbc.sql("DELETE FROM policy_version WHERE id = :id").param("id", v1).update())).isIn(51030, 547);
    }

    private Integer publish(UUID version, UUID user) {
        return db.jdbc.sql("""
                UPDATE policy_version SET status = 'PUBLISHED', effective_from = '2026-01-01', published_at = :now, published_by_user_id = :u
                WHERE id = :id
                """).param("now", Fixtures.nowUtc()).param("u", user).param("id", version).update();
    }

    @Test
    void modelVersionIdentityIsImmutableAndOnlyOneCanBeActive() {
        UUID m1 = fx.activeModel();
        UUID m2 = fx.activeModel();
        assertThat(sqlError(() -> db.jdbc.sql("UPDATE model_version SET sha256 = :s WHERE id = :id")
                .param("s", "f".repeat(64)).param("id", m1).update())).isEqualTo(51050);
        db.jdbc.sql("UPDATE model_version SET status = 'ACTIVE', activated_at = :now WHERE id = :id").param("now", Fixtures.nowUtc()).param("id", m1).update();
        assertThat(sqlError(() -> db.jdbc.sql("UPDATE model_version SET status = 'ACTIVE', activated_at = :now WHERE id = :id")
                .param("now", Fixtures.nowUtc()).param("id", m2).update())).isEqualTo(2601);
        db.jdbc.sql("UPDATE model_version SET status = 'RETIRED', retired_at = :now WHERE id = :id").param("now", Fixtures.nowUtc()).param("id", m1).update();
    }
}
