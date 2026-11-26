package ai.spendguard.audit;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.fault.FaultInjector;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.MlSim;
import ai.spendguard.support.TestFaults;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import ai.spendguard.support.WorkflowFx;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** AC-11.1 (journey reconstructable) and AC-11.3 (no state without audit): the fault-point sweep of Doc/07 section 9.3. */
class AuditAtomicityIT extends ApiIntegrationTest {

    static final List<String> SUBMIT_POINTS = List.of(FaultInjector.AFTER_STATE_UPDATE, FaultInjector.AFTER_ASSESSMENT_INSERT,
            FaultInjector.AFTER_AUDIT_INSERT, FaultInjector.BEFORE_COMMIT);
    static final List<String> DECISION_POINTS = List.of(FaultInjector.AFTER_STATE_UPDATE, FaultInjector.AFTER_DECISION_INSERT,
            FaultInjector.AFTER_AUDIT_INSERT, FaultInjector.BEFORE_COMMIT);

    @Autowired TestFaults.Armed faults;

    TenantFx t;
    UserFx admin;
    ApiClient empC;
    ApiClient revC;
    ApiClient auditor;
    WorkflowFx wf;
    MlSim ml;
    LocalDate day;

    @BeforeEach
    void setup() {
        t = fx.tenant();
        admin = fx.member(t, AppRole.TENANT_ADMIN);
        empC = fx.login(fx.member(t, AppRole.EMPLOYEE));
        revC = fx.login(fx.member(t, AppRole.REVIEWER));
        auditor = fx.login(fx.member(t, AppRole.AUDITOR));
        wf = new WorkflowFx(jdbc, fx);
        ml = new MlSim(jdbc);
        day = WorkflowFx.today().minusDays(3);
        wf.simplePolicy(t, admin.userId(), WorkflowFx.hotel("350.00"));
    }

    @AfterEach
    void disarm() {
        faults.disarm();
    }

    private int count(String sql, Object... p) {
        return wf.count(sql, p);
    }

    private int audit(String expenseId, String action) {
        return count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = :p1 AND outcome = 'SUCCESS'", UUID.fromString(expenseId), action);
    }

    private String versionOf(String id) {
        return wf.get(empC, t, id).json("version");
    }

    private List<String> journey(String expenseId) {
        Response r = auditor.get(fx.path(t, "/expenses/" + expenseId + "/audit-events?limit=200"));
        assertThat(r.status()).as(r.raw()).isEqualTo(200);
        List<String> actions = new ArrayList<>();
        r.node("items").forEach(n -> actions.add(n.get("action").asText()));
        return actions;
    }

    @Test
    void ac111_journeyOfAClarificationCaseIsReconstructableFromSubmissionToDecision() {
        JsonNode s = wf.createAndSubmit(empC, t, wf.body("Fairmont", "680.00", day));
        String id = s.get("expense").get("id").asText();
        ml.succeed(ml.revisionId(id, 1), "LOW");
        String token = wf.token(revC, t, id, 1);
        Response clar = revC.post(fx.path(t, "/expenses/" + id + "/decisions"), wf.decision("REQUEST_CLARIFICATION", 1, s.get("expense").get("version").asText(), token, "Why?"));
        assertThat(clar.status()).as(clar.raw()).isEqualTo(201);
        Map<String, Object> corrected = new LinkedHashMap<>(wf.body("Fairmont", "300.00", day));
        corrected.put("expectedVersion", clar.json("expense", "version"));
        Response edit = empC.put(fx.path(t, "/expenses/" + id), corrected);
        Response resub = wf.submit(empC, t, id, edit.json("version"), WorkflowFx.key(), "Typo");
        assertThat(resub.status()).as(resub.raw()).isEqualTo(200);
        ml.succeed(ml.revisionId(id, 2), "LOW");
        Response ok = revC.post(fx.path(t, "/expenses/" + id + "/decisions"),
                wf.decision("APPROVE", 2, resub.json("expense", "version"), wf.token(revC, t, id, 2), "Fine"));
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);

        assertThat(journey(id)).containsSubsequence("EXPENSE_CREATED", "EXPENSE_SUBMITTED", "POLICY_ASSESSED", "DUPLICATE_ASSESSED",
                "CLARIFICATION_REQUESTED", "EXPENSE_DRAFT_UPDATED", "EXPENSE_RESUBMITTED", "POLICY_ASSESSED", "DUPLICATE_ASSESSED", "EXPENSE_APPROVED");
        JsonNode events = auditor.get(fx.path(t, "/expenses/" + id + "/audit-events?limit=200")).node("items");
        JsonNode approved = null;
        for (JsonNode e : events) {
            if (e.get("action").asText().equals("EXPENSE_APPROVED")) {
                approved = e;
            }
        }
        assertThat(approved.get("revisionNo").asInt()).isEqualTo(2);
        assertThat(approved.get("after").get("observedEvidence").get("evidenceToken").asText()).startsWith("sha256:");
        assertThat(approved.get("after").get("reason").asText()).isEqualTo("Fine");
        // cross-check (Doc/07 section 11 step 5): every decision has exactly one success event, every frozen revision a (re)submission
        assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0", UUID.fromString(id))).isEqualTo(2);
        assertThat(audit(id, "CLARIFICATION_REQUESTED") + audit(id, "EXPENSE_APPROVED")).isEqualTo(2);
        assertThat(audit(id, "EXPENSE_SUBMITTED") + audit(id, "EXPENSE_RESUBMITTED")).isEqualTo(2);
        // descriptions never reach the audit trail
        assertThat(events.toString()).doesNotContain("Client workshop").doesNotContain("Typo");
    }

    // ------------------------------------------------------------------------------------------------ submit

    @Test
    void ac113_submitFaultAtEveryPointLeavesNoStateAndNoAudit_andTheSameKeyRetrySucceedsOnce() {
        for (String point : SUBMIT_POINTS) {
            JsonNode e = wf.create(empC, t, wf.body("Fault " + UUID.randomUUID(), "100.00", day));
            String id = e.get("id").asText();
            String key = WorkflowFx.key();
            faults.arm(point);
            Response r = wf.submit(empC, t, e, key);
            faults.disarm();
            assertThat(r.status()).as("%s: %s", point, r.raw()).isEqualTo(500);
            assertThat(wf.get(empC, t, id).json("status")).as(point).isEqualTo("DRAFT");
            assertThat(versionOf(id)).as(point).isEqualTo(e.get("version").asText());
            assertThat(count("SELECT COUNT(*) FROM expense_revision WHERE expense_id = :p0 AND submitted_at IS NOT NULL", UUID.fromString(id))).as(point).isZero();
            assertThat(count("SELECT COUNT(*) FROM policy_assessment WHERE expense_id = :p0", UUID.fromString(id))
                    + count("SELECT COUNT(*) FROM duplicate_assessment WHERE expense_id = :p0", UUID.fromString(id))
                    + count("SELECT COUNT(*) FROM ml_assessment WHERE expense_id = :p0", UUID.fromString(id))).as(point).isZero();
            assertThat(count("SELECT COUNT(*) FROM idempotency_record WHERE tenant_id = :p0 AND idempotency_key = :p1", t.id(), key)).as(point).isZero();
            assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0", UUID.fromString(id))).as("only EXPENSE_CREATED after " + point).isEqualTo(1);
            Response retry = wf.submit(empC, t, e, key);
            assertThat(retry.status()).as("%s retry: %s", point, retry.raw()).isEqualTo(200);
            assertThat(retry.header("Idempotent-Replayed")).isNull();
            assertThat(audit(id, "EXPENSE_SUBMITTED")).as(point).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM policy_assessment WHERE expense_id = :p0", UUID.fromString(id))).isEqualTo(1);
        }
    }

    @Test
    void ac113_resubmitFaultLeavesTheClarificationStateIntact() {
        for (String point : List.of(FaultInjector.AFTER_STATE_UPDATE, FaultInjector.AFTER_ASSESSMENT_INSERT, FaultInjector.BEFORE_COMMIT)) {
            JsonNode s = wf.createAndSubmit(empC, t, wf.body("Re " + UUID.randomUUID(), "100.00", day));
            String id = s.get("expense").get("id").asText();
            ml.succeed(ml.revisionId(id, 1), "LOW");
            Response clar = revC.post(fx.path(t, "/expenses/" + id + "/decisions"),
                    wf.decision("REQUEST_CLARIFICATION", 1, s.get("expense").get("version").asText(), wf.token(revC, t, id, 1), "Details?"));
            Response edit = empC.put(fx.path(t, "/expenses/" + id), withVersion(wf.body("Re changed " + UUID.randomUUID(), "101.00", day), clar.json("expense", "version")));
            assertThat(edit.status()).as(edit.raw()).isEqualTo(200);
            String key = WorkflowFx.key();
            faults.arm(point);
            Response r = wf.submit(empC, t, id, edit.json("version"), key, "More details");
            faults.disarm();
            assertThat(r.status()).as(point).isEqualTo(500);
            assertThat(wf.get(empC, t, id).json("status")).isEqualTo("NEEDS_CLARIFICATION");
            assertThat(versionOf(id)).isEqualTo(edit.json("version"));
            assertThat(count("SELECT COUNT(*) FROM expense_revision WHERE expense_id = :p0 AND revision_no = 2 AND submitted_at IS NULL", UUID.fromString(id))).as(point).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM policy_assessment WHERE expense_id = :p0", UUID.fromString(id))).as(point).isEqualTo(1);
            assertThat(audit(id, "EXPENSE_RESUBMITTED")).isZero();
            Response retry = wf.submit(empC, t, id, edit.json("version"), key, "More details");
            assertThat(retry.status()).as(retry.raw()).isEqualTo(200);
            assertThat(audit(id, "EXPENSE_RESUBMITTED")).isEqualTo(1);
        }
    }

    private static Map<String, Object> withVersion(Map<String, Object> body, String version) {
        Map<String, Object> m = new LinkedHashMap<>(body);
        m.put("expectedVersion", version);
        return m;
    }

    // ------------------------------------------------------------------------------------------------ decisions

    @Test
    void ac113_decisionFaultAtEveryPointLeavesNoDecisionNoStateChangeAndNoAudit() {
        for (String decision : List.of("APPROVE", "REJECT", "REQUEST_CLARIFICATION")) {
            for (String point : DECISION_POINTS) {
                JsonNode s = wf.createAndSubmit(empC, t, wf.body("Dec " + UUID.randomUUID(), "100.00", day));
                String id = s.get("expense").get("id").asText();
                String version = s.get("expense").get("version").asText();
                ml.succeed(ml.revisionId(id, 1), "LOW");
                String token = wf.token(revC, t, id, 1);
                String action = switch (decision) {
                    case "APPROVE" -> "EXPENSE_APPROVED";
                    case "REJECT" -> "EXPENSE_REJECTED";
                    default -> "CLARIFICATION_REQUESTED";
                };
                faults.arm(point);
                Response r = revC.post(fx.path(t, "/expenses/" + id + "/decisions"), wf.decision(decision, 1, version, token, "reason"));
                faults.disarm();
                String ctx = decision + " at " + point;
                assertThat(r.status()).as("%s: %s", ctx, r.raw()).isEqualTo(500);
                assertThat(wf.get(empC, t, id).json("status")).as(ctx).isEqualTo("SUBMITTED");
                assertThat(versionOf(id)).as(ctx).isEqualTo(version);
                assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0", UUID.fromString(id))).as(ctx).isZero();
                assertThat(audit(id, action)).as(ctx).isZero();
                assertThat(count("SELECT COUNT(*) FROM expense WHERE id = :p0 AND finalized_at IS NOT NULL", UUID.fromString(id))).as(ctx).isZero();
                Response retry = revC.post(fx.path(t, "/expenses/" + id + "/decisions"), wf.decision(decision, 1, version, token, "reason"));
                assertThat(retry.status()).as("%s retry: %s", ctx, retry.raw()).isEqualTo(201);
                assertThat(audit(id, action)).as(ctx).isEqualTo(1);
                assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0", UUID.fromString(id))).as(ctx).isEqualTo(1);
            }
        }
    }

    @Test
    void ac113_everySuccessAuditEventOfADecisionHasItsDecisionRowAndViceVersa() {
        Map<String, String> actions = Map.of("APPROVE", "EXPENSE_APPROVED", "REJECT", "EXPENSE_REJECTED", "REQUEST_CLARIFICATION", "CLARIFICATION_REQUESTED");
        for (var e : actions.entrySet()) {
            JsonNode s = wf.createAndSubmit(empC, t, wf.body("Rec " + UUID.randomUUID(), "100.00", day));
            String id = s.get("expense").get("id").asText();
            ml.succeed(ml.revisionId(id, 1), "LOW");
            assertThat(revC.post(fx.path(t, "/expenses/" + id + "/decisions"),
                    wf.decision(e.getKey(), 1, s.get("expense").get("version").asText(), wf.token(revC, t, id, 1), "r")).status()).isEqualTo(201);
        }
        assertThat(count("SELECT COUNT(*) FROM review_decision d WHERE d.tenant_id = :p0 AND NOT EXISTS (SELECT 1 FROM audit_event a WHERE a.expense_id = d.expense_id AND a.revision_no = d.revision_no AND a.outcome = 'SUCCESS' AND a.action IN ('EXPENSE_APPROVED','EXPENSE_REJECTED','CLARIFICATION_REQUESTED'))", t.id())).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_event a WHERE a.tenant_id = :p0 AND a.outcome = 'SUCCESS' AND a.action IN ('EXPENSE_APPROVED','EXPENSE_REJECTED','CLARIFICATION_REQUESTED') AND NOT EXISTS (SELECT 1 FROM review_decision d WHERE d.expense_id = a.expense_id AND d.revision_no = a.revision_no)", t.id())).isZero();
        assertThat(count("SELECT COUNT(*) FROM expense_revision r WHERE r.tenant_id = :p0 AND r.submitted_at IS NOT NULL AND NOT EXISTS (SELECT 1 FROM audit_event a WHERE a.expense_id = r.expense_id AND a.revision_no = r.revision_no AND a.action IN ('EXPENSE_SUBMITTED','EXPENSE_RESUBMITTED') AND a.outcome = 'SUCCESS')", t.id())).isZero();
    }
}
