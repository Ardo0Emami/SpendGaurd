package ai.spendguard.policy;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Categories, policies, versions, rules, full-replacement drafts and publication (AC-03.5, 03.6, 03.8; Doc/06 section 8). */
class PolicyAdminIT extends ApiIntegrationTest {

    TenantFx t;
    UserFx admin;
    ApiClient adminC;

    @BeforeEach
    void setup() {
        t = fx.tenant();
        admin = fx.member(t, AppRole.TENANT_ADMIN);
        adminC = fx.login(admin);
    }

    private static Map<String, Object> rule(String category, String amount, String ccy) {
        java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("category", category);
        m.put("limit", Map.of("amount", amount, "currency", ccy));
        return m;
    }

    private String newPolicy() {
        Response r = adminC.post(fx.path(t, "/policies"), Map.of("name", "P " + WorkflowFx.key()));
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return r.json("id");
    }

    private Response draft(String policy, String from) {
        return adminC.post(fx.path(t, "/policies/" + policy + "/versions"), Map.of("effectiveFrom", from));
    }

    private Response put(String policy, String version, String from, List<Map<String, Object>> rules, String ev) {
        return adminC.put(fx.path(t, "/policies/" + policy + "/versions/" + version), Map.of("effectiveFrom", from, "rules", rules, "expectedVersion", ev));
    }

    private Response publish(String policy, String version, String ev) {
        return adminC.post(fx.path(t, "/policies/" + policy + "/versions/" + version + "/publish"), Map.of("expectedVersion", ev));
    }

    /** Draft with one hotel rule, published; returns the published response. */
    private Response publishedVersion(String policy, String from, String limit) {
        Response d = draft(policy, from);
        assertThat(d.status()).as(d.raw()).isEqualTo(201);
        Response p = put(policy, d.json("id"), from, List.of(rule("HOTEL", limit, "CAD")), d.json("version"));
        assertThat(p.status()).as(p.raw()).isEqualTo(200);
        return publish(policy, d.json("id"), p.json("version"));
    }

    @Test
    void categoriesCreateUpdateAndPermissions() {
        Response c = adminC.post(fx.path(t, "/categories"), Map.of("code", "MEALS", "displayName", "Meals"));
        assertThat(c.status()).isEqualTo(201);
        assertThat(adminC.post(fx.path(t, "/categories"), Map.of("code", "MEALS", "displayName", "again")).code()).isEqualTo("DUPLICATE_RESOURCE");
        assertThat(adminC.post(fx.path(t, "/categories"), Map.of("code", "bad code", "displayName", "x")).code()).isEqualTo("VALIDATION_FAILED");
        Response u = adminC.put(fx.path(t, "/categories/MEALS"), Map.of("displayName", "Meals & snacks", "active", false, "expectedVersion", c.json("version")));
        assertThat(u.status()).as(u.raw()).isEqualTo(200);
        assertThat(u.node("active").asBoolean()).isFalse();
        assertThat(adminC.put(fx.path(t, "/categories/MEALS"), Map.of("displayName", "x", "active", true, "expectedVersion", c.json("version"))).code())
                .isEqualTo("STALE_VERSION");
        ApiClient emp = fx.login(fx.member(t, AppRole.EMPLOYEE));
        assertThat(emp.get(fx.path(t, "/categories?active=true")).status()).isEqualTo(200);
        assertThat(emp.get(fx.path(t, "/categories?active=true")).node("items")).extracting(n -> n.get("code").asText()).contains("HOTEL").doesNotContain("MEALS");
        assertThat(emp.post(fx.path(t, "/categories"), Map.of("code", "TAXI", "displayName", "Taxi")).status()).isEqualTo(403);
    }

    @Test
    void ac036_invalidRulesAreAllReportedTogetherAndNothingIsSaved() {
        String policy = newPolicy();
        Response d = draft(policy, WorkflowFx.today().toString());
        List<Map<String, Object>> rules = new ArrayList<>(List.of(
                rule("HOTEL", "0", "CAD"), rule("HOTEL", "-5.00", "USD"), rule("HOTEL", "abc", "EUR"), rule("HOTEL", "10.5", "JPY"),
                rule("HOTEL", "10.001", "CAD"), rule("HOTEL", "10.00", "XXX"), rule("NOPE", "10.00", "CAD"),
                Map.of("country", "ZZ", "limit", Map.of("amount", "10.00", "currency", "CAD")),
                Map.of("employeeRole", "GHOST", "limit", Map.of("amount", "10.00", "currency", "CAD")),
                Map.of("orgUnitId", java.util.UUID.randomUUID().toString(), "limit", Map.of("amount", "10.00", "currency", "CAD")),
                rule("HOTEL", "20.00", "GBP"), rule("HOTEL", "30.00", "GBP")));
        Response r = put(policy, d.json("id"), WorkflowFx.today().toString(), rules, d.json("version"));
        assertThat(r.status()).as(r.raw()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
        List<String> codes = new ArrayList<>();
        r.node("errors").forEach(n -> codes.add(n.get("code").asText()));
        assertThat(codes).contains("NOT_POSITIVE", "INVALID_FORMAT", "INVALID_SCALE", "UNSUPPORTED_CURRENCY", "UNKNOWN_REFERENCE", "INVALID_RULE");
        assertThat(r.node("errors").size()).isGreaterThanOrEqualTo(11);
        assertThat(adminC.get(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id"))).node("rules")).isEmpty();
        // malformed dates are field errors too
        Response bad = adminC.post(fx.path(t, "/policies/" + policy + "/versions"), Map.of("effectiveFrom", "2026-02-30"));
        assertThat(bad.status()).isIn(409, 422); // a draft already exists: either way nothing is created
        assertThat(put(policy, d.json("id"), "31/12/2026", List.of(rule("HOTEL", "1", "CAD")), d.json("version")).status()).isEqualTo(422);
    }

    @Test
    void publishValidationCodesAndImmutability() {
        String policy = newPolicy();
        Response d = draft(policy, "2020-01-01");
        assertThat(draft(policy, "2021-01-01").code()).isEqualTo("POLICY_DRAFT_EXISTS");
        assertThat(publish(policy, d.json("id"), d.json("version")).code()).isEqualTo("POLICY_VERSION_EMPTY");
        Response p = put(policy, d.json("id"), "2020-01-01", List.of(rule("HOTEL", "350.00", "CAD")), d.json("version"));
        assertThat(publish(policy, d.json("id"), d.json("version")).code()).isEqualTo("STALE_VERSION");
        Response pub = publish(policy, d.json("id"), p.json("version")); // first version may be dated in the past
        assertThat(pub.status()).as(pub.raw()).isEqualTo(200);
        assertThat(pub.json("status")).isEqualTo("PUBLISHED");
        assertThat(pub.node("rules").get(0).get("limit").get("amount").asText()).isEqualTo("350.00");
        assertThat(publish(policy, d.json("id"), pub.json("version")).code()).isEqualTo("POLICY_VERSION_NOT_DRAFT");
        // published versions are immutable (edit, delete, rule changes)
        assertThat(put(policy, d.json("id"), "2020-01-01", List.of(rule("HOTEL", "1.00", "CAD")), pub.json("version")).code()).isEqualTo("POLICY_VERSION_IMMUTABLE");
        assertThat(adminC.delete(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id"))).code()).isEqualTo("POLICY_VERSION_IMMUTABLE");
        assertThat(adminC.post(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id") + "/rules"), rule("HOTEL", "1.00", "CAD")).code())
                .isEqualTo("POLICY_VERSION_IMMUTABLE");
        // timeline: not after the latest -> 409, non-first dated in the past -> 409, tomorrow -> ok
        Response v2 = draft(policy, "2019-06-01");
        Response v2p = put(policy, v2.json("id"), "2019-06-01", List.of(rule("HOTEL", "400.00", "CAD")), v2.json("version"));
        assertThat(publish(policy, v2.json("id"), v2p.json("version")).code()).isEqualTo("POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST");
        LocalDate yesterday = WorkflowFx.today().minusDays(1);
        Response v2q = put(policy, v2.json("id"), yesterday.toString(), List.of(rule("HOTEL", "400.00", "CAD")), adminC.get(fx.path(t, "/policies/" + policy + "/versions/" + v2.json("id"))).json("version"));
        assertThat(publish(policy, v2.json("id"), v2q.json("version")).code()).isEqualTo("POLICY_EFFECTIVE_DATE_IN_PAST");
        Response v2r = put(policy, v2.json("id"), WorkflowFx.today().plusDays(1).toString(), List.of(rule("HOTEL", "400.00", "CAD")),
                adminC.get(fx.path(t, "/policies/" + policy + "/versions/" + v2.json("id"))).json("version"));
        assertThat(publish(policy, v2.json("id"), v2r.json("version")).status()).isEqualTo(200);
        // AC-03.8: creation, edits and publication are audited; rejected publishes are FAILURE events and no success
        List<String> actions = new ArrayList<>();
        adminC.get(fx.path(t, "/audit-events?resourceType=POLICY_VERSION&limit=200")).node("items")
                .forEach(n -> actions.add(n.get("action").asText() + ":" + n.get("outcome").asText()));
        assertThat(actions).contains("POLICY_DRAFT_CREATED:SUCCESS", "POLICY_DRAFT_UPDATED:SUCCESS", "POLICY_VERSION_PUBLISHED:SUCCESS",
                "POLICY_VERSION_PUBLISHED:FAILURE");
        assertThat(actions.stream().filter("POLICY_VERSION_PUBLISHED:SUCCESS"::equals).count()).isEqualTo(2);
    }

    @Test
    void rulesCanBeAddedUpdatedAndDeletedOnADraft() {
        String policy = newPolicy();
        Response d = draft(policy, "2020-01-01");
        String base = "/policies/" + policy + "/versions/" + d.json("id") + "/rules";
        Response a = adminC.post(fx.path(t, base), rule("HOTEL", "100.00", "CAD"));
        assertThat(a.status()).as(a.raw()).isEqualTo(201);
        assertThat(adminC.post(fx.path(t, base), rule("HOTEL", "200.00", "CAD")).code()).isEqualTo("VALIDATION_FAILED"); // identical definition
        java.util.LinkedHashMap<String, Object> upd = new java.util.LinkedHashMap<>(rule("HOTEL", "150.00", "CAD"));
        upd.put("expectedVersion", a.json("version"));
        Response u = adminC.put(fx.path(t, base + "/" + a.json("id")), upd);
        assertThat(u.status()).as(u.raw()).isEqualTo(200);
        assertThat(u.node("limit").get("amount").asText()).isEqualTo("150.00");
        assertThat(adminC.put(fx.path(t, base + "/" + a.json("id")), upd).code()).isEqualTo("STALE_VERSION");
        assertThat(adminC.delete(fx.path(t, base + "/" + a.json("id"))).status()).isEqualTo(204);
        assertThat(adminC.get(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id"))).node("rules")).isEmpty();
        assertThat(adminC.delete(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id"))).status()).isEqualTo(204);
        assertThat(draft(policy, "2020-01-01").status()).isEqualTo(201); // the slot is free again
    }

    @Test
    void visibilityAndPermissionsByRole() {
        String policy = newPolicy();
        Response d = draft(policy, "2020-01-01");
        ApiClient emp = fx.login(fx.member(t, AppRole.EMPLOYEE));
        ApiClient rev = fx.login(fx.member(t, AppRole.REVIEWER));
        assertThat(emp.get(fx.path(t, "/policies")).node("items")).isEmpty(); // only policies with a published version
        assertThat(emp.get(fx.path(t, "/policies/" + policy)).status()).isEqualTo(404);
        assertThat(emp.get(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id"))).status()).isEqualTo(404);
        Response p = put(policy, d.json("id"), "2020-01-01", List.of(rule("HOTEL", "350.00", "CAD")), d.json("version"));
        assertThat(publish(policy, d.json("id"), p.json("version")).status()).isEqualTo(200);
        assertThat(emp.get(fx.path(t, "/policies")).node("items")).hasSize(1);
        JsonNode detail = emp.get(fx.path(t, "/policies/" + policy)).json();
        assertThat(detail.get("versions")).hasSize(1);
        assertThat(detail.get("versions").get(0).get("rules")).hasSize(1);
        assertThat(emp.post(fx.path(t, "/policies"), Map.of("name", "nope")).status()).isEqualTo(403);
        assertThat(rev.post(fx.path(t, "/policies/" + policy + "/versions"), Map.of("effectiveFrom", "2030-01-01")).status()).isEqualTo(403);
        assertThat(rev.post(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id") + "/publish"), Map.of("expectedVersion", "x")).status()).isEqualTo(403);
        assertThat(adminC.post(fx.path(t, "/policies"), Map.of("name", detail.get("name").asText())).code()).isEqualTo("DUPLICATE_RESOURCE");
        // another tenant never sees it
        TenantFx other = fx.tenant();
        ApiClient otherAdmin = fx.login(fx.member(other, AppRole.TENANT_ADMIN));
        assertThat(otherAdmin.get(fx.path(other, "/policies/" + policy)).status()).isEqualTo(404);
    }

    @Test
    void concurrentPublishOfTheSameDraftHasExactlyOneWinner() throws Exception {
        String policy = newPolicy();
        Response d = draft(policy, "2020-01-01");
        Response p = put(policy, d.json("id"), "2020-01-01", List.of(rule("HOTEL", "350.00", "CAD")), d.json("version"));
        ApiClient second = fx.login(admin);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<Response> a = () -> { go.await(); return publish(policy, d.json("id"), p.json("version")); };
        Callable<Response> b = () -> {
            go.await();
            return second.post(fx.path(t, "/policies/" + policy + "/versions/" + d.json("id") + "/publish"), Map.of("expectedVersion", p.json("version")));
        };
        Future<Response> fa = pool.submit(a);
        Future<Response> fb = pool.submit(b);
        go.countDown();
        List<Integer> statuses = List.of(fa.get().status(), fb.get().status());
        pool.shutdown();
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM policy_version WHERE policy_id = :p AND status = 'PUBLISHED'").param("p", java.util.UUID.fromString(policy))
                .query(Integer.class).single()).isEqualTo(1);
    }
}
