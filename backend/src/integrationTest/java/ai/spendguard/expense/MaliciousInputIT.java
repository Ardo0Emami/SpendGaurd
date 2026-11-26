package ai.spendguard.expense;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import ai.spendguard.support.WorkflowFx;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** AC-N01 malicious input: SQL/markup payloads are inert data, oversized and unknown input is a 4xx, mass assignment and header injection do nothing. */
class MaliciousInputIT extends ApiIntegrationTest {

    TenantFx t;
    ApiClient emp;
    ApiClient reviewer;
    WorkflowFx wf;

    @BeforeEach
    void setup() {
        t = fx.tenant();
        UserFx admin = fx.member(t, AppRole.TENANT_ADMIN);
        emp = fx.login(fx.member(t, AppRole.EMPLOYEE));
        reviewer = fx.login(fx.member(t, AppRole.REVIEWER));
        wf = new WorkflowFx(jdbc, fx);
        wf.simplePolicy(t, admin.userId(), WorkflowFx.hotel("350.00"));
    }

    private LocalDate day() {
        return WorkflowFx.today().minusDays(2);
    }

    @Test
    void sqlInjectionAndMarkupPayloadsAreStoredAsInertTextAndNeverBreakQueries() {
        int tables = jdbc.sql("SELECT COUNT(*) FROM sys.tables").query(Integer.class).single();
        List<String> payloads = List.of("'; DROP TABLE expense; --", "' OR 1=1 --", "<script>alert(1)</script>", "\"><img src=x onerror=alert(1)>", "Robert'); DELETE FROM audit_event;--");
        for (String p : payloads) {
            Map<String, Object> body = wf.body(p, "120.00", day());
            body.put("description", p);
            JsonNode e = wf.create(emp, t, body);
            assertThat(e.get("currentRevision").get("merchant").asText()).isEqualTo(p);
            Response got = emp.get(fx.path(t, "/expenses/" + e.get("id").asText()));
            assertThat(got.status()).isEqualTo(200);
            assertThat(got.header("Content-Type")).contains("json");
            // the same payload as filter, search and sort values: parameterised, so no server error and no widened result
            for (String q : List.of("q=" + enc(p), "category=" + enc(p), "status=" + enc(p), "sort=" + enc(p))) {
                int s = reviewer.get(fx.path(t, "/review-queue?" + q)).status();
                assertThat(s).as("review-queue?%s", q).isBetween(200, 499);
                int s2 = emp.get(fx.path(t, "/expenses?" + q)).status();
                assertThat(s2).as("expenses?%s", q).isBetween(200, 499);
            }
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM sys.tables").query(Integer.class).single()).isEqualTo(tables);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM expense WHERE tenant_id = :t").param("t", t.id()).query(Integer.class).single()).isEqualTo(payloads.size());
    }

    @Test
    void oversizedAndMalformedBodiesAreClientErrorsNeverServerErrors() {
        Map<String, Object> big = wf.body("Hotel", "120.00", day());
        big.put("description", "x".repeat(2_000_000));
        int s = emp.post(fx.path(t, "/expenses"), big).status();
        assertThat(s).isBetween(400, 499);
        assertThat(emp.post(fx.path(t, "/expenses"), "{\"merchant\": ").status()).isBetween(400, 499);
        assertThat(emp.post(fx.path(t, "/expenses"), "[1,2,3]").status()).isBetween(400, 499);
        Map<String, Object> deep = wf.body("Hotel", "1e999", day());
        assertThat(emp.post(fx.path(t, "/expenses"), deep).status()).isBetween(400, 499);
    }

    @Test
    void massAssignmentOfStatusTenantAndOwnerIsRejectedOrIgnored() {
        Map<String, Object> body = new LinkedHashMap<>(wf.body("Fairmont", "120.00", day()));
        body.put("status", "APPROVED");
        body.put("tenantId", "00000000-0000-0000-0000-000000000001");
        body.put("employeeMembershipId", "00000000-0000-0000-0000-000000000002");
        Response r = emp.post(fx.path(t, "/expenses"), body);
        if (r.status() == 201) { // ignored is acceptable, but nothing may have been taken from the body
            assertThat(r.json().get("status").asText()).isEqualTo("DRAFT");
            assertThat(jdbc.sql("SELECT COUNT(*) FROM expense WHERE status = 'APPROVED' AND tenant_id = :t").param("t", t.id()).query(Integer.class).single()).isZero();
        } else {
            assertThat(r.status()).isBetween(400, 422);
        }
    }

    @Test
    void anUnsafeCorrelationIdIsReplacedAndNeverEchoed() {
        Response r = emp.send("GET", fx.path(t, "/expenses"), null, true, null, Map.of("X-Correlation-Id", "<script>alert(1)</script> ; x"));
        assertThat(r.status()).isEqualTo(200);
        String echoed = r.header("X-Correlation-Id");
        assertThat(echoed).matches("[A-Za-z0-9-]{8,64}");
    }

    private static String enc(String s) {
        return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8);
    }
}
