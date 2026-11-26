package ai.spendguard.expense;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import ai.spendguard.support.WorkflowFx;
import ai.spendguard.support.WorkflowFx.Rule;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** AC-03.1-03.5, 03.7: the deterministic policy assessment computed inside the submit transaction, over real HTTP. */
class PolicyAssessmentIT extends ApiIntegrationTest {

    TenantFx t;
    UserFx admin;
    UserFx emp;
    ApiClient empC;
    WorkflowFx wf;

    @BeforeEach
    void setup() {
        t = fx.tenant();
        admin = fx.member(t, AppRole.TENANT_ADMIN);
        emp = fx.member(t, AppRole.EMPLOYEE);
        empC = fx.login(emp);
        wf = new WorkflowFx(jdbc, fx);
    }

    private JsonNode policyOf(String amount, String ccy, LocalDate date) {
        JsonNode r = wf.createAndSubmit(empC, t, wf.body("Hotel " + UUID.randomUUID(), amount, ccy, date));
        return r.get("assessments").get("policy");
    }

    @Test
    void ac031_hotelLimit350_boundaryAndViolationWithExactExcess() {
        wf.simplePolicy(t, admin.userId(), WorkflowFx.hotel("350.00"));
        LocalDate d = WorkflowFx.today().minusDays(3);
        assertThat(policyOf("350.00", "CAD", d).get("overall").asText()).isEqualTo("COMPLIANT");
        JsonNode over = policyOf("350.01", "CAD", d);
        assertThat(over.get("overall").asText()).isEqualTo("VIOLATION");
        assertThat(over.get("ruleResults").get(0).get("excess").get("amount").asText()).isEqualTo("0.01");
        JsonNode big = policyOf("680.00", "CAD", d);
        assertThat(big.get("overall").asText()).isEqualTo("VIOLATION");
        assertThat(big.get("incomplete").asBoolean()).isFalse();
        JsonNode rr = big.get("ruleResults").get(0);
        assertThat(rr.get("outcome").asText()).isEqualTo("EXCEEDS_LIMIT");
        assertThat(rr.get("excess").get("amount").asText()).isEqualTo("330.00");
        assertThat(rr.get("limit").get("amount").asText()).isEqualTo("350.00");
        assertThat(rr.get("expenseAmount").get("amount").asText()).isEqualTo("680.00");
        assertThat(rr.get("ruleSnapshot").get("category").asText()).isEqualTo("HOTEL");
    }

    @Test
    void ac032_ruleScopeCountryRoleAndOrgUnitDescendants() {
        UUID sales = wf.orgUnit(t, "Sales", null);
        UUID east = wf.orgUnit(t, "East", sales);
        UUID finance = wf.orgUnit(t, "Finance", null);
        wf.place(emp.membershipId(), east, "STAFF");
        wf.simplePolicy(t, admin.userId(),
                new Rule("HOTEL", "DE", null, null, "10.00", "CAD"),            // other country: not applicable
                new Rule("HOTEL", null, "MANAGER", null, "10.00", "CAD"),       // other role
                new Rule("HOTEL", null, null, finance, "10.00", "CAD"),         // unrelated unit
                new Rule("HOTEL", null, null, sales, "100.00", "CAD"));         // parent unit applies to the child
        JsonNode p = policyOf("150.00", "CAD", WorkflowFx.today().minusDays(2));
        assertThat(p.get("ruleResults")).hasSize(1);
        assertThat(p.get("overall").asText()).isEqualTo("VIOLATION");
        // an owner without any unit matches no unit-scoped rule
        UserFx other = fx.member(t, AppRole.EMPLOYEE);
        JsonNode r = wf.createAndSubmit(fx.login(other), t, wf.body("X " + UUID.randomUUID(), "150.00", WorkflowFx.today().minusDays(2)));
        assertThat(r.get("assessments").get("policy").get("reasons").get(0).asText()).isEqualTo("NO_MATCHING_RULE");
    }

    @Test
    void ac033_overlappingRulesAllEvaluatedAndStored() {
        UUID sales = wf.orgUnit(t, "Sales", null);
        UUID east = wf.orgUnit(t, "East", sales);
        wf.place(emp.membershipId(), east, "STAFF");
        wf.simplePolicy(t, admin.userId(), WorkflowFx.hotel("350.00"), new Rule("HOTEL", "CA", "STAFF", null, "300.00", "CAD"),
                new Rule("HOTEL", null, null, sales, "330.00", "CAD"));
        JsonNode p = policyOf("320.00", "CAD", WorkflowFx.today().minusDays(2));
        assertThat(p.get("overall").asText()).isEqualTo("VIOLATION");
        assertThat(p.get("ruleResults")).hasSize(3);
        List<String> outcomes = new java.util.ArrayList<>();
        p.get("ruleResults").forEach(n -> outcomes.add(n.get("outcome").asText()));
        assertThat(outcomes).containsExactlyInAnyOrder("WITHIN_LIMIT", "EXCEEDS_LIMIT", "WITHIN_LIMIT");
    }

    @Test
    void ac034_versionSelectionByTransactionDate_includingTheBoundaryDay() {
        UUID policy = wf.policy(t, admin.userId(), "Travel");
        LocalDate v2From = WorkflowFx.today().minusDays(10);
        wf.publishedVersion(t, policy, admin.userId(), 1, LocalDate.of(2020, 1, 1), WorkflowFx.hotel("350.00"));
        wf.publishedVersion(t, policy, admin.userId(), 2, v2From, WorkflowFx.hotel("400.00"));
        assertThat(policyOf("380.00", "CAD", v2From.minusDays(1)).get("overall").asText()).isEqualTo("VIOLATION"); // v1: 380 > 350
        JsonNode onDay = policyOf("380.00", "CAD", v2From);
        assertThat(onDay.get("overall").asText()).isEqualTo("COMPLIANT");                                          // v2 is inclusive
        assertThat(onDay.get("policyVersion").get("effectiveFrom").asText()).isEqualTo(v2From.toString());
        assertThat(policyOf("400.00", "CAD", v2From).get("overall").asText()).isEqualTo("COMPLIANT");
        assertThat(policyOf("400.01", "CAD", v2From).get("overall").asText()).isEqualTo("VIOLATION");
        // the submission date never matters: today's submission of an old receipt is still governed by v1
        assertThat(policyOf("380.00", "CAD", v2From.minusDays(5)).get("overall").asText()).isEqualTo("VIOLATION");
    }

    @Test
    void ac034_futureVersion350to400_doesNotAffectTodaysExpenseAndDraftEditsNeverTouchSnapshots() {
        ApiClient adminC = fx.login(admin);
        UUID policy = wf.policy(t, admin.userId(), "Travel");
        wf.publishedVersion(t, policy, admin.userId(), 1, LocalDate.of(2020, 1, 1), WorkflowFx.hotel("350.00"));
        JsonNode submit = wf.createAndSubmit(empC, t, wf.body("Hotel A", "380.00", WorkflowFx.today().minusDays(1)));
        String expenseId = submit.get("expense").get("id").asText();
        String before = jdbc.sql("SELECT result_hash FROM policy_assessment WHERE expense_id = :e").param("e", UUID.fromString(expenseId)).query(String.class).single();
        // admin drafts and publishes v2 (CAD 400) effective tomorrow
        String base = "/policies/" + policy + "/versions";
        ApiClient.Response draft = adminC.post(fx.path(t, base), java.util.Map.of("effectiveFrom", WorkflowFx.today().plusDays(1).toString(), "copyFromVersionId", versionIdOf(policy)));
        assertThat(draft.status()).as(draft.raw()).isEqualTo(201);
        String vid = draft.json("id");
        ApiClient.Response edit = adminC.put(fx.path(t, base + "/" + vid), java.util.Map.of("effectiveFrom", WorkflowFx.today().plusDays(1).toString(),
                "rules", List.of(java.util.Map.of("category", "HOTEL", "limit", java.util.Map.of("amount", "400.00", "currency", "CAD"))),
                "expectedVersion", draft.json("version")));
        assertThat(edit.status()).as(edit.raw()).isEqualTo(200);
        ApiClient.Response pub = adminC.post(fx.path(t, base + "/" + vid + "/publish"), java.util.Map.of("expectedVersion", edit.json("version")));
        assertThat(pub.status()).as(pub.raw()).isEqualTo(200);
        assertThat(pub.json("status")).isEqualTo("PUBLISHED");
        // the stored assessment is unchanged and still points at v1 / limit 350
        assertThat(jdbc.sql("SELECT result_hash FROM policy_assessment WHERE expense_id = :e").param("e", UUID.fromString(expenseId)).query(String.class).single()).isEqualTo(before);
        ApiClient rev = fx.login(fx.member(t, AppRole.REVIEWER));
        JsonNode stored = rev.get(fx.path(t, "/expenses/" + expenseId + "/revisions/1/assessments/policy")).json();
        assertThat(stored.get("ruleResults").get(0).get("limit").get("amount").asText()).isEqualTo("350.00");
        // a new expense for today still evaluates against v1 (v2 starts tomorrow)
        assertThat(policyOf("380.00", "CAD", WorkflowFx.today()).get("overall").asText()).isEqualTo("VIOLATION");
    }

    private String versionIdOf(UUID policy) {
        return jdbc.sql("SELECT TOP 1 id FROM policy_version WHERE policy_id = :p ORDER BY version_no").param("p", policy).query(String.class).single();
    }

    @Test
    void ac037_notEvaluatedNeverCompliant_noPolicyNoRuleAndCurrencyMismatch() {
        // no policy at all
        JsonNode none = policyOf("10.00", "CAD", WorkflowFx.today().minusDays(4));
        assertThat(none.get("overall").asText()).isEqualTo("NOT_EVALUATED");
        assertThat(none.get("incomplete").asBoolean()).isTrue();
        assertThat(none.get("reasons").get(0).asText()).isEqualTo("NO_APPLICABLE_POLICY");
        // only a version that is not yet in force for the transaction date
        UUID policy = wf.policy(t, admin.userId(), "Late");
        wf.publishedVersion(t, policy, admin.userId(), 1, WorkflowFx.today().minusDays(1), WorkflowFx.hotel("350.00"));
        assertThat(policyOf("10.00", "CAD", WorkflowFx.today().minusDays(5)).get("reasons").get(0).asText()).isEqualTo("NO_APPLICABLE_POLICY");
        // version in force but no rule for the category
        wf.category(t, "AIRFARE");
        java.util.Map<String, Object> air = wf.body("Air " + UUID.randomUUID(), "500.00", WorkflowFx.today().minusDays(1));
        air.put("category", "AIRFARE");
        assertThat(wf.createAndSubmit(empC, t, air).get("assessments").get("policy").get("reasons").get(0).asText()).isEqualTo("NO_MATCHING_RULE");
        // currency mismatch: recorded, not converted, never compliant
        JsonNode usd = policyOf("300.00", "USD", WorkflowFx.today().minusDays(1));
        assertThat(usd.get("overall").asText()).isEqualTo("NOT_EVALUATED");
        assertThat(usd.get("reasons").get(0).asText()).isEqualTo("CURRENCY_MISMATCH");
        assertThat(usd.get("ruleResults").get(0).get("outcome").asText()).isEqualTo("CURRENCY_MISMATCH");
    }
}
