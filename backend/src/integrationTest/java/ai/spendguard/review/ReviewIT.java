package ai.spendguard.review;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.ApiClient;
import ai.spendguard.support.ApiClient.Response;
import ai.spendguard.support.ApiIntegrationTest;
import ai.spendguard.support.MlSim;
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

/** AC-06.1-06.7, self-review, queue, history per role (Doc/07 sections 1, 4-8, 10). */
class ReviewIT extends ApiIntegrationTest {

    record Sub(String id, String version, UUID revisionId) {}

    TenantFx t;
    UserFx admin;
    UserFx emp;
    UserFx revUser;
    ApiClient empC;
    ApiClient revC;
    WorkflowFx wf;
    MlSim ml;
    LocalDate day;

    @BeforeEach
    void setup() {
        t = fx.tenant();
        admin = fx.member(t, AppRole.TENANT_ADMIN);
        emp = fx.member(t, AppRole.EMPLOYEE);
        revUser = fx.member(t, AppRole.REVIEWER);
        empC = fx.login(emp);
        revC = fx.login(revUser);
        wf = new WorkflowFx(jdbc, fx);
        ml = new MlSim(jdbc);
        day = WorkflowFx.today().minusDays(3);
        wf.simplePolicy(t, admin.userId(), WorkflowFx.hotel("350.00"));
    }

    private Sub submit(String amount) {
        return submit(amount, "CAD", empC);
    }

    private Sub submit(String amount, String ccy, ApiClient c) {
        JsonNode r = wf.createAndSubmit(c, t, wf.body("Merchant " + UUID.randomUUID(), amount, ccy, day));
        String id = r.get("expense").get("id").asText();
        return new Sub(id, r.get("expense").get("version").asText(), ml.revisionId(id, 1));
    }

    /** Compliant, no duplicate, ML finished LOW: nothing to acknowledge. */
    private Sub clean() {
        Sub s = submit("100.00");
        ml.succeed(s.revisionId(), "LOW");
        return s;
    }

    private Response decide(ApiClient c, Sub s, String decision, String reason, String... acks) {
        return decide(c, s, 1, decision, reason, acks);
    }

    private Response decide(ApiClient c, Sub s, int rev, String decision, String reason, String... acks) {
        String token = wf.token(c, t, s.id(), rev);
        return c.post(fx.path(t, "/expenses/" + s.id() + "/decisions"), wf.decision(decision, rev, s.version(), token, reason, acks));
    }

    private String status(Sub s) {
        return wf.get(empC, t, s.id()).json("status");
    }

    private List<String> required(Response r) {
        List<String> out = new ArrayList<>();
        r.node("requiredAcknowledgements").forEach(n -> out.add(n.asText()));
        return out;
    }

    private int count(String sql, Object... p) {
        return wf.count(sql, p);
    }

    // ----------------------------------------------------------------------------------------------------- AC-06.1 / 06.2

    @Test
    void ac061_validTransitionsApproveRejectAndClarify() {
        Sub a = clean();
        Response ra = decide(revC, a, "APPROVE", "Looks fine");
        assertThat(ra.status()).as(ra.raw()).isEqualTo(201);
        assertThat(ra.json("expense", "status")).isEqualTo("APPROVED");
        assertThat(ra.json("decidedBy", "displayName")).isNotBlank();
        assertThat(status(a)).isEqualTo("APPROVED");
        assertThat(count("SELECT COUNT(*) FROM expense WHERE id = :p0 AND finalized_at IS NOT NULL", UUID.fromString(a.id()))).isEqualTo(1);
        Sub r = clean();
        Response rr = decide(revC, r, "REJECT", "Not allowed");
        assertThat(rr.json("expense", "status")).isEqualTo("REJECTED");
        Sub c = clean();
        Response rc = decide(revC, c, "REQUEST_CLARIFICATION", "Which client?");
        assertThat(rc.json("expense", "status")).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(count("SELECT COUNT(*) FROM expense WHERE id = :p0 AND finalized_at IS NULL", UUID.fromString(c.id()))).isEqualTo(1);
    }

    @Test
    void ac062_invalidTransitionsAndGuards() {
        Sub a = clean();
        Response ok = decide(revC, a, "APPROVE", "ok");
        assertThat(ok.status()).isEqualTo(201);
        // a second decision with the fresh version: the expense is final
        String token = wf.token(revC, t, a.id(), 1);
        Response again = revC.post(fx.path(t, "/expenses/" + a.id() + "/decisions"), wf.decision("REJECT", 1, ok.json("expense", "version"), token, "x"));
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("INVALID_STATE_TRANSITION");
        assertThat(revC.post(fx.path(t, "/expenses/" + a.id() + "/decisions"), wf.decision("REJECT", 1, a.version(), token, "x")).code()).isEqualTo("STALE_VERSION");
        assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0", UUID.fromString(a.id()))).isEqualTo(1);
        // blank reason / missing token are validation errors; nothing changes
        Sub b = clean();
        Response blank = revC.post(fx.path(t, "/expenses/" + b.id() + "/decisions"), wf.decision("REJECT", 1, b.version(), wf.token(revC, t, b.id(), 1), "   "));
        assertThat(blank.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(blank.node("errors").get(0).get("field").asText()).isEqualTo("reason");
        Map<String, Object> noToken = wf.decision("REJECT", 1, b.version(), "x", "r");
        noToken.remove("evidenceToken");
        assertThat(revC.post(fx.path(t, "/expenses/" + b.id() + "/decisions"), noToken).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(status(b)).isEqualTo("SUBMITTED");
        // drafts are invisible to reviewers; other roles cannot decide
        JsonNode draft = wf.create(empC, t, wf.body("Draft", "1.00", day));
        assertThat(revC.post(fx.path(t, "/expenses/" + draft.get("id").asText() + "/decisions"), wf.decision("REJECT", 1, draft.get("version").asText(), "sha256:x", "r")).status()).isEqualTo(404);
        assertThat(empC.post(fx.path(t, "/expenses/" + b.id() + "/decisions"), wf.decision("REJECT", 1, b.version(), "sha256:x", "r")).status()).isEqualTo(403);
        ApiClient auditor = fx.login(fx.member(t, AppRole.AUDITOR));
        assertThat(auditor.post(fx.path(t, "/expenses/" + b.id() + "/decisions"), wf.decision("REJECT", 1, b.version(), "sha256:x", "r")).status()).isEqualTo(403);
        // the stale-revision guard
        assertThat(revC.post(fx.path(t, "/expenses/" + b.id() + "/decisions"), wf.decision("REJECT", 7, b.version(), wf.token(revC, t, b.id(), 1), "r")).code()).isEqualTo("REVISION_NOT_CURRENT");
    }

    // ----------------------------------------------------------------------------------------------------- AC-06.3

    @Test
    void ac063_competingDecisionsExactlyOneWins() throws Exception {
        Sub s = clean();
        ApiClient other = fx.login(fx.member(t, AppRole.REVIEWER));
        String token = wf.token(revC, t, s.id(), 1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<Response> a = pool.submit(() -> { go.await(); return revC.post(fx.path(t, "/expenses/" + s.id() + "/decisions"), wf.decision("APPROVE", 1, s.version(), token, "approve")); });
        Future<Response> b = pool.submit(() -> { go.await(); return other.post(fx.path(t, "/expenses/" + s.id() + "/decisions"), wf.decision("REJECT", 1, s.version(), token, "reject")); });
        go.countDown();
        List<Integer> statuses = List.of(a.get().status(), b.get().status());
        pool.shutdown();
        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        Response loser = a.get().status() == 409 ? a.get() : b.get();
        assertThat(loser.code()).isIn("STALE_VERSION", "INVALID_STATE_TRANSITION");
        assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0", UUID.fromString(s.id()))).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action IN ('EXPENSE_APPROVED','EXPENSE_REJECTED') AND outcome = 'SUCCESS'", UUID.fromString(s.id()))).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'DECISION_CONFLICT' AND outcome = 'CONFLICT'", UUID.fromString(s.id()))).isEqualTo(1);
        assertThat(List.of("APPROVED", "REJECTED")).contains(status(s));
    }

    // ----------------------------------------------------------------------------------------------------- AC-06.4

    @Test
    void ac064_acknowledgementsAreRequiredToApprove() {
        // policy violation
        Sub v = submit("680.00");
        ml.succeed(v.revisionId(), "LOW");
        Response miss = decide(revC, v, "APPROVE", "by exception");
        assertThat(miss.status()).isEqualTo(422);
        assertThat(miss.code()).isEqualTo("ACKNOWLEDGEMENT_REQUIRED");
        assertThat(required(miss)).containsExactly("POLICY_VIOLATION");
        assertThat(miss.node("missingAcknowledgements").get(0).asText()).isEqualTo("POLICY_VIOLATION");
        assertThat(status(v)).isEqualTo("SUBMITTED");
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'ACKNOWLEDGEMENT_MISSING' AND outcome = 'FAILURE'", UUID.fromString(v.id()))).isEqualTo(1);
        Response unknown = decide(revC, v, "APPROVE", "x", "NOT_A_CODE");
        assertThat(unknown.code()).isEqualTo("VALIDATION_FAILED");
        Response ok = decide(revC, v, "APPROVE", "by exception", "POLICY_VIOLATION", "ELEVATED_ML_RISK" /* over-acknowledging is allowed */);
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
        assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0 AND required_signals_json = '[\"POLICY_VIOLATION\"]'", UUID.fromString(v.id()))).isEqualTo(1);
        // incomplete evaluation (currency mismatch)
        Sub inc = submit("300.00", "USD", empC);
        ml.succeed(inc.revisionId(), "LOW");
        assertThat(required(decide(revC, inc, "APPROVE", "x"))).containsExactly("ASSESSMENT_INCOMPLETE");
        // elevated ML risk
        Sub el = submit("100.00");
        ml.succeed(el.revisionId(), "ELEVATED");
        assertThat(required(decide(revC, el, "APPROVE", "x"))).containsExactly("ELEVATED_ML_RISK");
        // ML pending, failed, unavailable: never treated as low risk
        Sub pending = submit("100.00");
        assertThat(required(decide(revC, pending, "APPROVE", "x"))).containsExactly("ASSESSMENT_UNAVAILABLE");
        Sub failed = submit("100.00");
        ml.fail(failed.revisionId());
        assertThat(required(decide(revC, failed, "APPROVE", "x"))).containsExactly("ASSESSMENT_UNAVAILABLE");
        Sub na = submit("100.00");
        ml.unavailable(na.revisionId());
        assertThat(required(decide(revC, na, "APPROVE", "x"))).containsExactly("ASSESSMENT_UNAVAILABLE");
        // ML unavailable does not block the review: approve with the acknowledgement, reject without
        assertThat(decide(revC, na, "APPROVE", "x", "ASSESSMENT_UNAVAILABLE").status()).isEqualTo(201);
        assertThat(decide(revC, failed, "REJECT", "no ack needed").status()).isEqualTo(201);
        // clarification needs no acknowledgements either, even on a violation
        Sub viol = submit("999.00");
        Response clar = decide(revC, viol, "REQUEST_CLARIFICATION", "why so much?");
        assertThat(clar.status()).isEqualTo(201);
        assertThat(clar.node("acknowledgedSignals")).isEmpty();
        // duplicate
        Sub d1 = submit("55.00", "CAD", empC);
        JsonNode dupBody = wf.createAndSubmit(empC, t, wf.body(jdbc.sql("SELECT merchant FROM expense_revision WHERE expense_id = :e").param("e", UUID.fromString(d1.id())).query(String.class).single(), "55.00", day));
        Sub d2 = new Sub(dupBody.get("expense").get("id").asText(), dupBody.get("expense").get("version").asText(), ml.revisionId(dupBody.get("expense").get("id").asText(), 1));
        ml.succeed(d2.revisionId(), "LOW");
        assertThat(required(decide(revC, d2, "APPROVE", "x"))).containsExactly("POSSIBLE_DUPLICATE");
    }

    // ----------------------------------------------------------------------------------------------------- AC-06.x D1

    @Test
    void evidenceChangedWhenMlCompletesBetweenGetAndDecide_andObservedEvidenceIsImmutable() {
        Sub s = submit("100.00");
        String stale = wf.token(revC, t, s.id(), 1);
        ml.succeed(s.revisionId(), "LOW");
        Response r = revC.post(fx.path(t, "/expenses/" + s.id() + "/decisions"), wf.decision("APPROVE", 1, s.version(), stale, "ok", "ASSESSMENT_UNAVAILABLE"));
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("EVIDENCE_CHANGED");
        String current = r.json("currentEvidenceToken");
        assertThat(current).isNotEqualTo(stale).isEqualTo(wf.token(revC, t, s.id(), 1));
        assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0", UUID.fromString(s.id()))).isZero();
        assertThat(status(s)).isEqualTo("SUBMITTED");
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'DECISION_CONFLICT' AND outcome = 'CONFLICT'", UUID.fromString(s.id()))).isEqualTo(1);
        // re-read: ASSESSMENT_UNAVAILABLE is no longer required
        Response ok = revC.post(fx.path(t, "/expenses/" + s.id() + "/decisions"), wf.decision("APPROVE", 1, s.version(), current, "ok"));
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
        assertThat(ok.node("observedEvidence", "assessments")).hasSize(3);
        assertThat(ok.json("observedEvidence", "evidenceToken")).isEqualTo(current);
        // a result recorded after a decision never changes it (D1): decide on a pending ML, then complete the ML
        Sub late = submit("100.00");
        Response d = decide(revC, late, "APPROVE", "approve while pending", "ASSESSMENT_UNAVAILABLE");
        assertThat(d.status()).as(d.raw()).isEqualTo(201);
        String observedBefore = jdbc.sql("SELECT observed_evidence_json FROM review_decision WHERE expense_id = :e").param("e", UUID.fromString(late.id())).query(String.class).single();
        assertThat(observedBefore).contains("PENDING");
        ml.succeed(late.revisionId(), "ELEVATED");
        assertThat(jdbc.sql("SELECT observed_evidence_json FROM review_decision WHERE expense_id = :e").param("e", UUID.fromString(late.id())).query(String.class).single()).isEqualTo(observedBefore);
        assertThat(status(late)).isEqualTo("APPROVED");
        JsonNode listed = revC.get(fx.path(t, "/expenses/" + late.id() + "/decisions")).node("items").get(0);
        assertThat(listed.get("observedEvidence").toString()).contains("PENDING").doesNotContain("ELEVATED");
        assertThat(count("SELECT COUNT(*) FROM review_decision WHERE expense_id = :p0 AND ml_assessment_id IS NOT NULL", UUID.fromString(late.id()))).isEqualTo(1);
        // append-only at the database: the application login cannot rewrite a decision
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> jdbc.sql("UPDATE review_decision SET reason = 'tampered' WHERE expense_id = :e").param("e", UUID.fromString(late.id())).update());
    }

    // ----------------------------------------------------------------------------------------------------- AC-06.5

    @Test
    void ac065_clarificationAndResubmissionCreateANewRevisionWithHistory() {
        Sub s = submit("680.00");
        ml.succeed(s.revisionId(), "LOW");
        Response clar = decide(revC, s, "REQUEST_CLARIFICATION", "Why 680 for one night?");
        assertThat(clar.status()).isEqualTo(201);
        String v = clar.json("expense", "version");
        // resubmitting without any change or response is refused
        assertThat(wf.submit(empC, t, s.id(), v, WorkflowFx.key(), null).code()).isEqualTo("NO_CHANGES_ON_RESUBMIT");
        // the employee edits: a working revision 2 appears, revision 1 stays frozen
        Map<String, Object> corrected = new java.util.LinkedHashMap<>(wf.body("Merchant " + UUID.randomUUID(), "300.00", day));
        corrected.put("expectedVersion", v);
        Response edit = empC.put(fx.path(t, "/expenses/" + s.id()), corrected);
        assertThat(edit.status()).as(edit.raw()).isEqualTo(200);
        assertThat(edit.json("status")).isEqualTo("NEEDS_CLARIFICATION");
        assertThat(edit.json("currentRevisionNo")).isEqualTo("2");
        assertThat(empC.get(fx.path(t, "/expenses/" + s.id() + "/revisions")).node("items")).hasSize(2);
        assertThat(revC.get(fx.path(t, "/expenses/" + s.id() + "/revisions")).node("items")).hasSize(1); // the working revision is owner-only
        assertThat(revC.get(fx.path(t, "/expenses/" + s.id() + "/revisions/2")).status()).isEqualTo(404);
        Response resub = wf.submit(empC, t, s.id(), edit.json("version"), WorkflowFx.key(), "The rate was a mistake");
        assertThat(resub.status()).as(resub.raw()).isEqualTo(200);
        assertThat(resub.json("revisionNo")).isEqualTo("2");
        assertThat(resub.node("assessments", "policy", "overall").asText()).isEqualTo("COMPLIANT"); // new assessments for revision 2
        assertThat(count("SELECT COUNT(*) FROM policy_assessment WHERE expense_id = :p0", UUID.fromString(s.id()))).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM ml_assessment WHERE expense_id = :p0", UUID.fromString(s.id()))).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM expense_revision WHERE expense_id = :p0 AND revision_no = 2 AND material_change = 1 AND clarification_response IS NOT NULL", UUID.fromString(s.id()))).isEqualTo(1);
        // a decision on the superseded revision is refused
        String t1 = wf.token(revC, t, s.id(), 1);
        assertThat(revC.post(fx.path(t, "/expenses/" + s.id() + "/decisions"), wf.decision("APPROVE", 1, resub.json("expense", "version"), t1, "x", "ASSESSMENT_UNAVAILABLE")).code())
                .isEqualTo("REVISION_NOT_CURRENT");
        // revision 2 can be approved; revision 1 and its decision remain accessible
        Response ok = decide(revC, new Sub(s.id(), resub.json("expense", "version"), null), 2, "APPROVE", "fine now", "ASSESSMENT_UNAVAILABLE");
        assertThat(ok.status()).as(ok.raw()).isEqualTo(201);
        assertThat(revC.get(fx.path(t, "/expenses/" + s.id() + "/decisions")).node("items")).hasSize(2);
        assertThat(revC.get(fx.path(t, "/expenses/" + s.id() + "/revisions/1/assessments/policy")).json("overall")).isEqualTo("VIOLATION");
        // history: the employee sees decisions, reasons and the clarification dialogue but no duplicate / ML content
        JsonNode eh = empC.get(fx.path(t, "/expenses/" + s.id() + "/history")).node("items");
        List<String> kinds = new ArrayList<>();
        eh.forEach(n -> kinds.add(n.get("kind").asText()));
        assertThat(kinds).contains("REVISION_SUBMITTED", "DECISION", "STATUS_CHANGED", "CLARIFICATION_MESSAGE");
        assertThat(eh.toString()).contains("Why 680 for one night?").contains("The rate was a mistake").doesNotContain("assessmentSummary").doesNotContain("riskLevel");
        // the reviewer additionally gets assessment summaries
        JsonNode rh = revC.get(fx.path(t, "/expenses/" + s.id() + "/history")).node("items");
        assertThat(rh.toString()).contains("assessmentSummary").contains("VIOLATION").doesNotContain("matches").doesNotContain("score");
        assertThat(rh.get(0).get("kind").asText()).isEqualTo("REVISION_SUBMITTED"); // oldest first
    }

    // ----------------------------------------------------------------------------------------------------- AC-06.7

    @Test
    void ac067_feedbackIsImmutableSeparateFromTheDecisionAndOnePerAssessmentAndReviewer() {
        Sub s = clean();
        String path = fx.path(t, "/expenses/" + s.id() + "/revisions/1/feedback");
        Response one = revC.post(path, Map.of("items", List.of(Map.of("signal", "POLICY", "usefulness", "USEFUL"), Map.of("signal", "ML", "usefulness", "NOT_USEFUL", "comment", "noisy"))));
        assertThat(one.status()).as(one.raw()).isEqualTo(201);
        assertThat(one.node()).hasSize(2);
        assertThat(one.node().get(1).get("modelVersion").asText()).startsWith("test-model-");
        assertThat(status(s)).isEqualTo("SUBMITTED"); // feedback never changes state
        // repeating one assessment rejects the whole request: DUPLICATE is not stored either
        Response again = revC.post(path, Map.of("items", List.of(Map.of("signal", "DUPLICATE", "usefulness", "USEFUL"), Map.of("signal", "POLICY", "usefulness", "INCONCLUSIVE"))));
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("FEEDBACK_ALREADY_RECORDED");
        assertThat(count("SELECT COUNT(*) FROM review_feedback WHERE expense_id = :p0", UUID.fromString(s.id()))).isEqualTo(2);
        // another reviewer gives their own feedback on the same assessments
        ApiClient other = fx.login(fx.member(t, AppRole.REVIEWER));
        assertThat(other.post(path, Map.of("items", List.of(Map.of("signal", "POLICY", "usefulness", "NOT_USEFUL")))).status()).isEqualTo(201);
        // feedback after the decision is allowed and independent of it
        assertThat(decide(revC, s, "APPROVE", "ok").status()).isEqualTo(201);
        assertThat(revC.post(path, Map.of("items", List.of(Map.of("signal", "DUPLICATE", "usefulness", "USEFUL")))).status()).isEqualTo(201);
        assertThat(revC.get(path).node("items")).hasSize(4);
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'REVIEW_FEEDBACK_RECORDED'", UUID.fromString(s.id()))).isEqualTo(4);
        // validation, permissions, ML signal without an assessment
        assertThat(revC.post(path, Map.of("items", List.of(Map.of("signal", "NOPE", "usefulness", "USEFUL")))).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(empC.post(path, Map.of("items", List.of(Map.of("signal", "POLICY", "usefulness", "USEFUL")))).status()).isEqualTo(403);
        assertThat(empC.get(path).status()).isEqualTo(403);
    }

    // ----------------------------------------------------------------------------------------------------- self-review

    @Test
    void selfReviewIsForbiddenEverywhereEvenWithBothRoles() {
        UserFx both = fx.member(t, AppRole.EMPLOYEE, AppRole.REVIEWER);
        ApiClient bothC = fx.login(both);
        Sub own = submit("100.00", "CAD", bothC);
        String token = wf.token(revC, t, own.id(), 1);
        Response d = bothC.post(fx.path(t, "/expenses/" + own.id() + "/decisions"), wf.decision("APPROVE", 1, own.version(), token, "me", "ASSESSMENT_UNAVAILABLE"));
        assertThat(d.status()).isEqualTo(403);
        assertThat(d.code()).isEqualTo("SELF_REVIEW_FORBIDDEN");
        assertThat(bothC.post(fx.path(t, "/expenses/" + own.id() + "/decisions"), wf.decision("REQUEST_CLARIFICATION", 1, own.version(), token, "me")).code()).isEqualTo("SELF_REVIEW_FORBIDDEN");
        assertThat(bothC.post(fx.path(t, "/expenses/" + own.id() + "/revisions/1/feedback"), Map.of("items", List.of(Map.of("signal", "POLICY", "usefulness", "USEFUL")))).code())
                .isEqualTo("SELF_REVIEW_FORBIDDEN");
        assertThat(wf.get(bothC, t, own.id()).json("status")).isEqualTo("SUBMITTED");
        assertThat(count("SELECT COUNT(*) FROM audit_event WHERE expense_id = :p0 AND action = 'DECISION_DENIED' AND outcome = 'DENIED'", UUID.fromString(own.id()))).isEqualTo(2);
        // the queue excludes it, another reviewer sees it
        assertThat(bothC.get(fx.path(t, "/review-queue")).node("items")).extracting(n -> n.get("id").asText()).doesNotContain(own.id());
        assertThat(revC.get(fx.path(t, "/review-queue")).node("items")).extracting(n -> n.get("id").asText()).contains(own.id());
        // on their own expense they only get the employee views
        assertThat(bothC.get(fx.path(t, "/expenses/" + own.id() + "/history")).node("items").toString()).doesNotContain("assessmentSummary");
        assertThat(bothC.get(fx.path(t, "/expenses/" + own.id() + "/revisions/1/assessments")).node("duplicate")).isNull();
        assertThat(decide(revC, own, "REJECT", "someone else decides").status()).isEqualTo(201);
    }

    // ----------------------------------------------------------------------------------------------------- queue and read models

    @Test
    void reviewQueueFiltersAndRoleVisibility() {
        Sub viol = submit("680.00");
        ml.succeed(viol.revisionId(), "ELEVATED");
        Sub fine = clean();
        JsonNode all = revC.get(fx.path(t, "/review-queue")).json();
        assertThat(all.get("items")).hasSize(2);
        JsonNode first = all.get("items").get(0);
        assertThat(first.get("policy").get("overall").asText()).isIn("VIOLATION", "COMPLIANT");
        assertThat(first.get("employee").get("displayName").asText()).isNotNull();
        assertThat(revC.get(fx.path(t, "/review-queue?hasViolation=true")).node("items")).extracting(n -> n.get("id").asText()).containsExactly(viol.id());
        assertThat(revC.get(fx.path(t, "/review-queue?riskLevel=ELEVATED")).node("items")).extracting(n -> n.get("id").asText()).containsExactly(viol.id());
        assertThat(revC.get(fx.path(t, "/review-queue?possibleDuplicate=true")).node("items")).isEmpty();
        assertThat(revC.get(fx.path(t, "/review-queue?mlStatus=SUCCEEDED&sort=amount,desc")).node("items").get(0).get("ml").get("score")).isNotNull();
        assertThat(revC.get(fx.path(t, "/review-queue?bogus=1")).code()).isEqualTo("UNKNOWN_PARAMETER");
        decide(revC, fine, "REJECT", "no");
        assertThat(revC.get(fx.path(t, "/review-queue")).node("items")).hasSize(1);
        assertThat(revC.get(fx.path(t, "/review-queue?status=REJECTED")).node("items")).hasSize(1);
        assertThat(empC.get(fx.path(t, "/review-queue")).status()).isEqualTo(403);
        // the reviewer's full-tenant expense list excludes drafts and is allowed only with EXPENSE_READ_ANY
        assertThat(revC.get(fx.path(t, "/expenses?scope=all&hasViolation=true")).node("items")).hasSize(1);
        // assessments: owner gets the policy part only
        JsonNode bundle = empC.get(fx.path(t, "/expenses/" + viol.id() + "/revisions/1/assessments")).json();
        assertThat(bundle.get("policy").get("overall").asText()).isEqualTo("VIOLATION");
        assertThat(bundle.has("ml")).isFalse();
        assertThat(bundle.has("evidenceToken")).isFalse();
        JsonNode full = revC.get(fx.path(t, "/expenses/" + viol.id() + "/revisions/1/assessments")).json();
        assertThat(full.get("ml").get("riskLevel").asText()).isEqualTo("ELEVATED");
        assertThat(full.get("evidenceToken").asText()).startsWith("sha256:");
        // history permissions: foreign employee 404, auditor and admin 403
        ApiClient other = fx.login(fx.member(t, AppRole.EMPLOYEE));
        assertThat(other.get(fx.path(t, "/expenses/" + viol.id() + "/history")).status()).isEqualTo(404);
        assertThat(other.get(fx.path(t, "/expenses/" + viol.id() + "/revisions/1/assessments")).status()).isEqualTo(404);
        assertThat(fx.login(fx.member(t, AppRole.AUDITOR)).get(fx.path(t, "/expenses/" + viol.id() + "/history")).status()).isEqualTo(403);
        assertThat(fx.login(admin).get(fx.path(t, "/expenses/" + viol.id() + "/history")).status()).isEqualTo(403);
        // another tenant: the reviewer of tenant B never sees tenant A's expenses
        TenantFx t2 = fx.tenant();
        ApiClient foreignRev = fx.login(fx.member(t2, AppRole.REVIEWER));
        assertThat(foreignRev.get(fx.path(t2, "/expenses/" + viol.id())).status()).isEqualTo(404);
        assertThat(foreignRev.post(fx.path(t2, "/expenses/" + viol.id() + "/decisions"), wf.decision("REJECT", 1, viol.version(), "sha256:x", "r")).status()).isEqualTo(404);
        assertThat(foreignRev.get(fx.path(t, "/review-queue")).status()).isEqualTo(404);
    }
}
