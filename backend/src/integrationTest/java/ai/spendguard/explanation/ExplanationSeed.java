package ai.spendguard.explanation;

import ai.spendguard.support.Fixtures;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Inserts submitted expenses with their persisted assessments directly (policy/expense/ML code is not part of this module). */
final class ExplanationSeed {

    record Exp(UUID tenantId, UUID expenseId, UUID ownerMembershipId, UUID revision1, UUID ml1) {}

    private final JdbcClient jdbc;
    private final Fixtures raw;

    ExplanationSeed(JdbcClient jdbc) {
        this.jdbc = jdbc;
        this.raw = new Fixtures(jdbc);
    }

    /** HOTEL expense of {@code amount} CAD with a 350.00 CAD rule, no duplicate, ML SUCCEEDED with {@code risk}. */
    Exp expense(TenantFx t, UserFx owner, String amount, String risk) {
        return expense(t, owner, amount, risk, false);
    }

    Exp expense(TenantFx t, UserFx owner, String amount, String risk, boolean duplicate) {
        UUID expenseId = raw.id();
        UUID rev = raw.id();
        LocalDateTime now = Fixtures.nowUtc();
        jdbc.sql("""
                INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no, last_submitted_revision_no, last_submitted_at)
                VALUES (:id, :t, :o, 'SUBMITTED', 1, 1, :now)""").param("id", expenseId).param("t", t.id()).param("o", owner.membershipId())
                .param("now", now).update();
        revision(t, expenseId, owner.membershipId(), rev, 1, amount, "Aurora Hotel 07", "Conference stay, 2 nights", now);
        policy(t, owner, expenseId, rev, 1, amount);
        UUID dupId = raw.id();
        jdbc.sql("""
                INSERT INTO duplicate_assessment (id, tenant_id, expense_id, revision_id, status, match_count, normalization_version, match_key_hash, evaluated_at)
                VALUES (:id, :t, :e, :r, :s, :c, 1, :h, :now)""").param("id", dupId).param("t", t.id()).param("e", expenseId).param("r", rev)
                .param("s", duplicate ? "POSSIBLE_DUPLICATE" : "NO_MATCH").param("c", duplicate ? 1 : 0).param("h", "1".repeat(64)).param("now", now).update();
        if (duplicate) {
            UUID otherE = raw.id();
            UUID otherR = raw.id();
            jdbc.sql("""
                    INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no, last_submitted_revision_no, last_submitted_at)
                    VALUES (:id, :t, :o, 'SUBMITTED', 1, 1, :now)""").param("id", otherE).param("t", t.id()).param("o", owner.membershipId())
                    .param("now", now.minusDays(1)).update();
            revision(t, otherE, owner.membershipId(), otherR, 1, amount, "Aurora Hotel 07", "Earlier stay", now.minusDays(1));
            jdbc.sql("""
                    INSERT INTO duplicate_match (id, tenant_id, assessment_id, expense_id, matched_expense_id, matched_revision_id, match_type)
                    VALUES (:id, :t, :a, :e, :me, :mr, 'EXACT_BASELINE')""").param("id", raw.id()).param("t", t.id()).param("a", dupId)
                    .param("e", expenseId).param("me", otherE).param("mr", otherR).update();
        }
        UUID ml = raw.id();
        jdbc.sql("""
                INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, status, is_active, generation, created_at)
                VALUES (:id, :t, :e, :r, 'PENDING', 1, 0, :now)""").param("id", ml).param("t", t.id()).param("e", expenseId).param("r", rev)
                .param("now", now).update();
        if (risk != null) {
            completeMl(t, ml, risk, "0.214000");
        }
        return new Exp(t.id(), expenseId, owner.membershipId(), rev, ml);
    }

    /** ML completion: PENDING to SUCCEEDED (the only kind of update this table sees from the explanation point of view). */
    void completeMl(TenantFx t, UUID ml, String risk, String score) {
        UUID model = raw.activeModel();
        jdbc.sql("""
                UPDATE ml_assessment SET status = 'SUCCEEDED', model_version_id = :m, score = :s, threshold = 0.88, risk_level = :r,
                    qualifiers_json = '[]', signals_json = :sig, completed_at = :now
                WHERE tenant_id = :t AND id = :id""").param("m", model).param("s", new BigDecimal(score)).param("r", risk)
                .param("sig", "{\"signals\":[{\"group\":\"AMOUNT_VS_PEERS\",\"observations\":{\"amount\":\"680.00\",\"currency\":\"CAD\","
                        + "\"peerMedian\":\"212.40\",\"peerCount\":500},\"inference\":\"Amount is high relative to historical expenses.\"}]}")
                .param("now", Fixtures.nowUtc()).param("t", t.id()).param("id", ml).update();
    }

    /** An ML reassessment (D14): the old active row is deactivated, a new generation completes with another score. */
    void reassessMl(TenantFx t, Exp e, UUID oldMl, UUID revisionId, String risk, String score) {
        jdbc.sql("UPDATE ml_assessment SET is_active = 0 WHERE tenant_id = :t AND id = :id").param("t", t.id()).param("id", oldMl).update();
        UUID ml = raw.id();
        jdbc.sql("""
                INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, status, is_active, generation, created_at)
                VALUES (:id, :t, :e, :r, 'PENDING', 1, 1, :now)""").param("id", ml).param("t", t.id()).param("e", e.expenseId())
                .param("r", revisionId).param("now", Fixtures.nowUtc()).update();
        completeMl(t, ml, risk, score);
    }

    /** A resubmission: revision 2 with its own assessments; the expense now points at it. */
    UUID resubmit(TenantFx t, UserFx owner, Exp e, String amount) {
        UUID rev2 = raw.id();
        LocalDateTime now = Fixtures.nowUtc();
        revision(t, e.expenseId(), owner.membershipId(), rev2, 2, amount, "Aurora Hotel 07", "Conference stay, 2 nights", now);
        policy(t, owner, e.expenseId(), rev2, 2, amount);
        jdbc.sql("""
                INSERT INTO duplicate_assessment (id, tenant_id, expense_id, revision_id, status, match_count, normalization_version, match_key_hash, evaluated_at)
                VALUES (:id, :t, :e, :r, 'NO_MATCH', 0, 1, :h, :now)""").param("id", raw.id()).param("t", t.id()).param("e", e.expenseId())
                .param("r", rev2).param("h", "2".repeat(64)).param("now", now).update();
        UUID ml = raw.id();
        jdbc.sql("""
                INSERT INTO ml_assessment (id, tenant_id, expense_id, revision_id, status, is_active, generation, created_at)
                VALUES (:id, :t, :e, :r, 'PENDING', 1, 0, :now)""").param("id", ml).param("t", t.id()).param("e", e.expenseId()).param("r", rev2)
                .param("now", now).update();
        completeMl(t, ml, "LOW", "0.100000");
        jdbc.sql("UPDATE expense SET current_revision_no = 2, last_submitted_revision_no = 2 WHERE tenant_id = :t AND id = :e")
                .param("t", t.id()).param("e", e.expenseId()).update();
        return ml;
    }

    private void revision(TenantFx t, UUID expenseId, UUID owner, UUID rev, int no, String amount, String merchant, String description, LocalDateTime now) {
        jdbc.sql("""
                INSERT INTO expense_revision (id, tenant_id, expense_id, employee_membership_id, revision_no, transaction_date, category_code,
                    merchant, merchant_normalized, amount, currency, country, description, employee_role_code, submitted_at)
                VALUES (:id, :t, :e, :o, :n, :d, 'HOTEL', :m, :mn, :a, 'CAD', 'CA', :desc, 'STAFF', :now)""").param("id", rev).param("t", t.id())
                .param("e", expenseId).param("o", owner).param("n", no).param("d", LocalDate.of(2026, 10, 13)).param("m", merchant)
                .param("mn", merchant.toLowerCase()).param("a", new BigDecimal(amount)).param("desc", description).param("now", now).update();
    }

    private void policy(TenantFx t, UserFx creator, UUID expenseId, UUID rev, int no, String amount) {
        UUID policyId = raw.id();
        UUID version = raw.id();
        UUID rule = raw.id();
        UUID pa = raw.id();
        LocalDateTime now = Fixtures.nowUtc();
        BigDecimal a = new BigDecimal(amount);
        BigDecimal limit = new BigDecimal("350.00");
        boolean exceeds = a.compareTo(limit) > 0;
        jdbc.sql("INSERT INTO policy (id, tenant_id, name, created_by_user_id) VALUES (:id, :t, :n, :u)").param("id", policyId).param("t", t.id())
                .param("n", "Travel " + policyId).param("u", creator.userId()).update();
        jdbc.sql("""
                INSERT INTO policy_version (id, tenant_id, policy_id, version_no, status, created_by_user_id)
                VALUES (:id, :t, :p, 1, 'DRAFT', :u)""").param("id", version).param("t", t.id()).param("p", policyId)
                .param("u", creator.userId()).update();
        jdbc.sql("""
                INSERT INTO policy_rule (id, tenant_id, policy_version_id, sort_order, name, category_code, limit_amount, limit_currency)
                VALUES (:id, :t, :v, 1, N'Travel / HOTEL', 'HOTEL', 350.00, 'CAD')""").param("id", rule).param("t", t.id()).param("v", version).update();
        jdbc.sql("""
                UPDATE policy_version SET status = 'PUBLISHED', effective_from = '2025-01-01', published_at = :now, published_by_user_id = :u
                WHERE id = :id""").param("id", version).param("u", creator.userId()).param("now", now).update();
        jdbc.sql("""
                INSERT INTO policy_assessment (id, tenant_id, expense_id, revision_id, revision_no, overall_result, incomplete, reasons_json, context_json,
                    input_hash, result_hash, engine_version, evaluated_at)
                VALUES (:id, :t, :e, :r, :n, :res, 0, '[]', :ctx, :h, :h, 'test', :now)""").param("id", pa).param("t", t.id()).param("e", expenseId)
                .param("r", rev).param("n", no).param("res", exceeds ? "VIOLATION" : "COMPLIANT")
                .param("ctx", "{\"versions\":[{\"versionNo\":1,\"effectiveFrom\":\"2025-01-01\"}]}").param("h", "0".repeat(64)).param("now", now).update();
        jdbc.sql("""
                INSERT INTO policy_assessment_rule_result (id, tenant_id, assessment_id, policy_version_id, rule_id, outcome, evaluated_amount,
                    expense_currency, limit_amount, limit_currency, excess_amount, rule_snapshot_json)
                VALUES (:id, :t, :a, :v, :r, :o, :ev, 'CAD', 350.00, 'CAD', :ex, :snap)""").param("id", raw.id()).param("t", t.id()).param("a", pa)
                .param("v", version).param("r", rule).param("o", exceeds ? "EXCEEDS_LIMIT" : "WITHIN_LIMIT").param("ev", a)
                .param("ex", exceeds ? a.subtract(limit) : null, java.sql.Types.DECIMAL)
                .param("snap", "{\"category\":\"HOTEL\",\"country\":null,\"employeeRole\":null,\"name\":\"Travel / HOTEL\"}").update();
    }
}
