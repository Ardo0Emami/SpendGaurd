package ai.spendguard.support;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.support.TestFixtures.TenantFx;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Seeding and request helpers for the policy / expense / review integration tests (P4). */
public final class WorkflowFx {

    public record Rule(String category, String country, String role, UUID unit, String amount, String currency) {}

    private final JdbcClient jdbc;
    private final TestFixtures fx;

    public WorkflowFx(JdbcClient jdbc, TestFixtures fx) {
        this.jdbc = jdbc;
        this.fx = fx;
    }

    /** Tenant-local date of the fixture tenants (America/Toronto). */
    public static LocalDate today() {
        return LocalDate.now(ZoneId.of("America/Toronto"));
    }

    public static Rule hotel(String limit) {
        return new Rule("HOTEL", null, null, null, limit, "CAD");
    }

    public UUID policy(TenantFx t, UUID creatorUserId, String name) {
        UUID id = fx.id();
        jdbc.sql("INSERT INTO policy (id, tenant_id, name, created_by_user_id, created_at) VALUES (:id, :t, :n, :u, :now)")
                .param("id", id).param("t", t.id()).param("n", name).param("u", creatorUserId).param("now", TestFixtures.nowUtc()).update();
        return id;
    }

    /** A PUBLISHED version written directly (any effective date, ascending order per policy). */
    public UUID publishedVersion(TenantFx t, UUID policyId, UUID creatorUserId, int no, LocalDate from, Rule... rules) {
        UUID id = fx.id();
        jdbc.sql("""
                        INSERT INTO policy_version (id, tenant_id, policy_id, version_no, status, effective_from, created_by_user_id)
                        VALUES (:id, :t, :p, :no, 'DRAFT', :d, :u)""").param("id", id).param("t", t.id()).param("p", policyId).param("no", no)
                .param("d", from).param("u", creatorUserId).update();
        int order = 1;
        for (Rule r : rules) {
            jdbc.sql("""
                            INSERT INTO policy_rule (id, tenant_id, policy_version_id, sort_order, category_code, country_code, employee_role_code,
                                org_unit_id, limit_amount, limit_currency)
                            VALUES (:id, :t, :v, :o, :c, :co, :r, :u, :a, :cur)""").param("id", fx.id()).param("t", t.id()).param("v", id)
                    .param("o", order++).param("c", r.category()).param("co", r.country()).param("r", r.role()).param("u", r.unit())
                    .param("a", new java.math.BigDecimal(r.amount())).param("cur", r.currency()).update();
        }
        jdbc.sql("UPDATE policy_version SET status = 'PUBLISHED', published_at = :now, published_by_user_id = :u WHERE id = :id")
                .param("now", TestFixtures.nowUtc()).param("u", creatorUserId).param("id", id).update();
        return id;
    }

    /** One policy with one PUBLISHED version effective long ago. */
    public UUID simplePolicy(TenantFx t, UUID creatorUserId, Rule... rules) {
        UUID p = policy(t, creatorUserId, "Policy " + TestFixtures.randomSuffix());
        publishedVersion(t, p, creatorUserId, 1, LocalDate.of(2020, 1, 1), rules);
        return p;
    }

    public UUID orgUnit(TenantFx t, String name, UUID parent) {
        UUID id = fx.id();
        jdbc.sql("INSERT INTO org_unit (id, tenant_id, parent_id, name) VALUES (:id, :t, :p, :n)")
                .param("id", id).param("t", t.id()).param("p", parent).param("n", name).update();
        return id;
    }

    public void place(UUID membershipId, UUID orgUnit, String role) {
        jdbc.sql("UPDATE membership SET org_unit_id = :u, employee_role_code = :r WHERE id = :m")
                .param("u", orgUnit).param("r", role).param("m", membershipId).update();
    }

    public void category(TenantFx t, String code) {
        jdbc.sql("INSERT INTO expense_category (tenant_id, code, display_name, sort_order) VALUES (:t, :c, :c, 9)")
                .param("t", t.id()).param("c", code).update();
    }

    public Map<String, Object> body(String merchant, String amount, LocalDate date) {
        return body(merchant, amount, "CAD", date);
    }

    public Map<String, Object> body(String merchant, String amount, String currency, LocalDate date) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transactionDate", date.toString());
        m.put("category", "HOTEL");
        m.put("merchant", merchant);
        m.put("amount", Map.of("amount", amount, "currency", currency));
        m.put("country", "CA");
        m.put("description", "Client workshop");
        m.put("receiptRef", "R-1");
        return m;
    }

    public static String key() {
        return "key-" + UUID.randomUUID();
    }

    public JsonNode create(ApiClient c, TenantFx t, Map<String, Object> body) {
        ApiClient.Response r = c.post(fx.path(t, "/expenses"), body);
        assertThat(r.status()).as("create: %s", r.raw()).isEqualTo(201);
        return r.json();
    }

    public ApiClient.Response submit(ApiClient c, TenantFx t, JsonNode expense, String key) {
        return submit(c, t, expense.get("id").asText(), expense.get("version").asText(), key, null);
    }

    public ApiClient.Response submit(ApiClient c, TenantFx t, String id, String version, String key, String clarification) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", version);
        if (clarification != null) {
            body.put("clarificationResponse", clarification);
        }
        return c.postWithHeaders(fx.path(t, "/expenses/" + id + "/submit"), body, Map.of("Idempotency-Key", key));
    }

    /** Creates and submits an expense; returns the submit response (asserted 200). */
    public JsonNode createAndSubmit(ApiClient c, TenantFx t, Map<String, Object> body) {
        JsonNode e = create(c, t, body);
        ApiClient.Response r = submit(c, t, e, key());
        assertThat(r.status()).as("submit: %s", r.raw()).isEqualTo(200);
        return r.json();
    }

    public ApiClient.Response get(ApiClient c, TenantFx t, String id) {
        return c.get(fx.path(t, "/expenses/" + id));
    }

    public Map<String, Object> decision(String decision, int revisionNo, String version, String token, String reason, String... acks) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("decision", decision);
        m.put("revisionNo", revisionNo);
        m.put("expectedVersion", version);
        m.put("evidenceToken", token);
        m.put("reason", reason);
        if (acks.length > 0) {
            m.put("acknowledgedSignals", java.util.List.of(acks));
        }
        return m;
    }

    public String token(ApiClient reviewer, TenantFx t, String expenseId, int rev) {
        ApiClient.Response r = reviewer.get(fx.path(t, "/expenses/" + expenseId + "/revisions/" + rev + "/assessments"));
        assertThat(r.status()).as("bundle: %s", r.raw()).isEqualTo(200);
        return r.json("evidenceToken");
    }

    public int count(String sql, Object... params) {
        var q = jdbc.sql(sql);
        for (int i = 0; i < params.length; i++) {
            q = q.param("p" + i, params[i]);
        }
        return q.query(Integer.class).single();
    }
}
