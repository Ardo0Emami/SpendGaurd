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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** AC-05.1-05.5: exact-baseline duplicate detection inside the submit transaction (Doc/06 section 11). */
class DuplicateIT extends ApiIntegrationTest {

    TenantFx t;
    UserFx admin;
    UserFx emp;
    ApiClient empC;
    ApiClient reviewer;
    WorkflowFx wf;
    LocalDate day;

    @BeforeEach
    void setup() {
        t = fx.tenant();
        admin = fx.member(t, AppRole.TENANT_ADMIN);
        emp = fx.member(t, AppRole.EMPLOYEE);
        empC = fx.login(emp);
        reviewer = fx.login(fx.member(t, AppRole.REVIEWER));
        wf = new WorkflowFx(jdbc, fx);
        day = WorkflowFx.today().minusDays(3);
    }

    private String dupStatus(JsonNode submit) {
        return submit.get("assessments").get("duplicate").get("status").asText();
    }

    @Test
    void ac051_secondIdenticalSubmissionIsFlaggedAndTheFirstIsNot_andItCoexistsWithACompliantPolicy() {
        wf.simplePolicy(t, admin.userId(), WorkflowFx.hotel("350.00"));
        JsonNode first = wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "120.00", day));
        JsonNode second = wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "120.00", day));
        assertThat(dupStatus(first)).isEqualTo("NO_MATCH");
        assertThat(dupStatus(second)).isEqualTo("POSSIBLE_DUPLICATE");
        assertThat(second.get("assessments").get("policy").get("overall").asText()).isEqualTo("COMPLIANT"); // AC-05.4: independent signals
        assertThat(second.get("assessments").get("duplicate").get("matches")).isEmpty(); // employees never see the matched expenses
        String secondId = second.get("expense").get("id").asText();
        JsonNode dup = reviewer.get(fx.path(t, "/expenses/" + secondId + "/revisions/1/assessments/duplicate")).json();
        assertThat(dup.get("status").asText()).isEqualTo("POSSIBLE_DUPLICATE");
        assertThat(dup.get("matchType").asText()).isEqualTo("EXACT_BASELINE");
        assertThat(dup.get("matches").get(0).get("expenseId").asText()).isEqualTo(first.get("expense").get("id").asText());
        assertThat(dup.get("matches").get(0).get("revisionNo").asInt()).isEqualTo(1);
        // the earlier assessment is not rewritten
        String firstId = first.get("expense").get("id").asText();
        assertThat(reviewer.get(fx.path(t, "/expenses/" + firstId + "/revisions/1/assessments/duplicate")).json("status")).isEqualTo("NO_MATCH");
        // employees cannot read the duplicate assessment at all (HC7)
        assertThat(empC.get(fx.path(t, "/expenses/" + secondId + "/revisions/1/assessments/duplicate")).status()).isEqualTo(403);
        // a different amount, date or category is not a duplicate
        assertThat(dupStatus(wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "120.01", day)))).isEqualTo("NO_MATCH");
        assertThat(dupStatus(wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "120.00", day.minusDays(1))))).isEqualTo("NO_MATCH");
    }

    @Test
    void ac052_ac053_otherEmployeesAndOtherTenantsNeverMatch() {
        wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "120.00", day));
        ApiClient colleague = fx.login(fx.member(t, AppRole.EMPLOYEE));
        assertThat(dupStatus(wf.createAndSubmit(colleague, t, wf.body("Hilton Toronto", "120.00", day)))).isEqualTo("NO_MATCH");
        TenantFx t2 = fx.tenant();
        ApiClient foreign = fx.login(fx.member(t2, AppRole.EMPLOYEE));
        assertThat(dupStatus(wf.createAndSubmit(foreign, t2, wf.body("Hilton Toronto", "120.00", day)))).isEqualTo("NO_MATCH");
    }

    @Test
    void merchantNormalizationIgnoresCaseWhitespaceAndFullWidth() {
        wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "99.00", day));
        assertThat(dupStatus(wf.createAndSubmit(empC, t, wf.body("  HILTON   toronto ", "99.00", day)))).isEqualTo("POSSIBLE_DUPLICATE");
        assertThat(dupStatus(wf.createAndSubmit(empC, t, wf.body("ＨＩＬＴＯＮ Toronto", "99.00", day)))).isEqualTo("POSSIBLE_DUPLICATE");
        assertThat(dupStatus(wf.createAndSubmit(empC, t, wf.body("Hilton Ottawa", "99.00", day)))).isEqualTo("NO_MATCH");
    }

    @Test
    void ac052_ownRevisionsAreExcludedOnResubmissionAndOnlyTheLatestRevisionOfOthersCounts() {
        // E1 (rev 1 = 130.00, later corrected to 120.00 via clarification), E2 compares only with E1's latest revision
        JsonNode e1 = wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "130.00", day));
        String id1 = e1.get("expense").get("id").asText();
        String v1 = e1.get("expense").get("version").asText();
        Response clar = reviewer.post(fx.path(t, "/expenses/" + id1 + "/decisions"), decisionWithAllAcks("REQUEST_CLARIFICATION", id1, v1, "Please check the amount"));
        assertThat(clar.status()).as(clar.raw()).isEqualTo(201);
        Response edit = empC.put(fx.path(t, "/expenses/" + id1), withVersion(wf.body("Hilton Toronto", "120.00", day), clar.json("expense", "version")));
        assertThat(edit.status()).as(edit.raw()).isEqualTo(200);
        Response resub = wf.submit(empC, t, id1, edit.json("version"), WorkflowFx.key(), "Corrected");
        assertThat(resub.status()).as(resub.raw()).isEqualTo(200);
        assertThat(resub.json("revisionNo")).isEqualTo("2");
        assertThat(resub.node("assessments", "duplicate", "status").asText()).isEqualTo("NO_MATCH"); // never matches its own revision 1 or 2
        assertThat(dupStatus(wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "130.00", day)))).isEqualTo("NO_MATCH"); // superseded value
        assertThat(dupStatus(wf.createAndSubmit(empC, t, wf.body("Hilton Toronto", "120.00", day)))).isEqualTo("POSSIBLE_DUPLICATE");
    }

    private Map<String, Object> decisionWithAllAcks(String decision, String expenseId, String version, String reason) {
        String token = wf.token(reviewer, t, expenseId, jdbc.sql("SELECT current_revision_no FROM expense WHERE id = :e").param("e", UUID.fromString(expenseId)).query(Integer.class).single());
        int rev = jdbc.sql("SELECT current_revision_no FROM expense WHERE id = :e").param("e", UUID.fromString(expenseId)).query(Integer.class).single();
        return wf.decision(decision, rev, version, token, reason, "POLICY_VIOLATION", "ASSESSMENT_INCOMPLETE", "POSSIBLE_DUPLICATE", "ELEVATED_ML_RISK", "ASSESSMENT_UNAVAILABLE");
    }

    private static Map<String, Object> withVersion(Map<String, Object> body, String version) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(body);
        m.put("expectedVersion", version);
        return m;
    }

    @Test
    void ac055_concurrentIdenticalSubmissionsFlagExactlyTheLaterCommitter() throws Exception {
        for (int round = 0; round < 5; round++) {
            String merchant = "Race " + UUID.randomUUID();
            ApiClient a = fx.login(emp);
            ApiClient b = fx.login(emp);
            JsonNode ea = wf.create(a, t, wf.body(merchant, "42.00", day));
            JsonNode eb = wf.create(b, t, wf.body(merchant, "42.00", day));
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<Response> fa = pool.submit(() -> { go.await(); return wf.submit(a, t, ea, WorkflowFx.key()); });
            Future<Response> fb = pool.submit(() -> { go.await(); return wf.submit(b, t, eb, WorkflowFx.key()); });
            go.countDown();
            List<String> statuses = new ArrayList<>();
            for (Response r : List.of(fa.get(), fb.get())) {
                assertThat(r.status()).as(r.raw()).isEqualTo(200);
                statuses.add(r.node("assessments", "duplicate", "status").asText());
            }
            pool.shutdown();
            assertThat(statuses).as("round %d", round).containsExactlyInAnyOrder("NO_MATCH", "POSSIBLE_DUPLICATE");
        }
    }
}
