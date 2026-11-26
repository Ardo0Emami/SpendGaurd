package ai.spendguard.db;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.assessment.persistence.MlAssessmentRepository;
import ai.spendguard.assessment.persistence.OutboxTaskRepository;
import ai.spendguard.review.persistence.ReviewDecisionRepository;
import ai.spendguard.review.persistence.ReviewDecisionRepository.Decision;
import ai.spendguard.shared.db.RevisionLock;
import ai.spendguard.support.Fixtures;
import ai.spendguard.support.Fixtures.Submitted;
import ai.spendguard.support.TestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** SG-001 / D1: the revision lock (UPDLOCK, READCOMMITTEDLOCK) serializes decisions and ML evidence changes under RCSI. */
class RevisionLockIT {

    static TestDatabase db;
    static Fixtures fx;
    static MlAssessmentRepository ml;
    static ReviewDecisionRepository decisions;
    static ExecutorService pool;
    static UUID tenant;
    static UUID reviewer;
    static UUID owner;
    static UUID model;

    @BeforeAll
    static void setUp() {
        db = TestDatabase.migrated("sg_revlock");
        db.assertRcsiOn();
        fx = new Fixtures(db.jdbc);
        ml = new MlAssessmentRepository(db.jdbc, new OutboxTaskRepository(db.jdbc));
        decisions = new ReviewDecisionRepository(db.jdbc, new ObjectMapper());
        pool = Executors.newFixedThreadPool(4);
        tenant = fx.tenant();
        owner = fx.membership(tenant, fx.user("owner"));
        reviewer = fx.membership(tenant, fx.user("reviewer"));
        model = fx.activeModel();
    }

    @AfterAll
    static void tearDown() {
        pool.shutdownNow();
    }

    private Submitted newSubmitted(String merchant) {
        return fx.submittedExpense(tenant, owner, merchant, LocalDate.of(2026, 11, 20), new BigDecimal("120.00"), "NO_MATCH");
    }

    private Decision approve(Submitted s) {
        return new Decision(fx.id(), tenant, s.expenseId(), s.revisionId(), 1, "APPROVE", "looks fine",
                fx.expenseRowVersion(tenant, s.expenseId()), s.policyAssessmentId(), s.duplicateAssessmentId(), reviewer, Fixtures.nowUtc());
    }

    private void markMlFailed(Submitted s) {
        db.jdbc.sql("UPDATE ml_assessment SET status = 'FAILED', error_code = 'ML_TIMEOUT', completed_at = :now WHERE id = :id")
                .param("now", Fixtures.nowUtc()).param("id", s.mlAssessmentId()).update();
    }

    @Test
    void mlCompletionBlocksUntilTheDecisionCommits_andTheDecisionKeepsWhatItObserved() throws Exception {
        Submitted s = newSubmitted("revlock-block");
        CountDownLatch decisionHoldsLock = new CountDownLatch(1);
        CountDownLatch releaseDecision = new CountDownLatch(1);
        long[] decisionCommittedAt = new long[1];

        CompletableFuture<Void> decision = CompletableFuture.runAsync(() -> db.inTx(() -> {
            decisions.decide(approve(s), () -> {
                decisionHoldsLock.countDown();
                await(releaseDecision);
            });
            return null;
        }), pool).thenRun(() -> decisionCommittedAt[0] = System.nanoTime());

        assertThat(decisionHoldsLock.await(10, TimeUnit.SECONDS)).isTrue();

        long[] workerFinishedAt = new long[1];
        CompletableFuture<Boolean> worker = CompletableFuture.supplyAsync(() -> db.inTx(() ->
                ml.completeSucceeded(tenant, s.revisionId(), s.mlAssessmentId(), model, new BigDecimal("0.91"),
                        new BigDecimal("0.50"), "ELEVATED", Fixtures.nowUtc())), pool)
                .whenComplete((r, e) -> workerFinishedAt[0] = System.nanoTime());

        // the completion transaction must wait on the revision lock for as long as the decision transaction is open
        Thread.sleep(1500);
        assertThat(worker.isDone()).as("ML completion blocked by the revision lock").isFalse();
        assertThat(db.jdbc.sql("SELECT status FROM ml_assessment WHERE id = :id").param("id", s.mlAssessmentId()).query(String.class).single())
                .isEqualTo("PENDING");

        releaseDecision.countDown();
        decision.get(10, TimeUnit.SECONDS);
        assertThat(worker.get(10, TimeUnit.SECONDS)).isTrue();
        assertThat(workerFinishedAt[0]).as("worker finished after the decision committed").isGreaterThanOrEqualTo(decisionCommittedAt[0]);

        // decision unchanged; the observed (older) ML state is what is persisted; the later result is stored
        assertThat(db.jdbc.sql("SELECT status FROM expense WHERE id = :id").param("id", s.expenseId()).query(String.class).single())
                .isEqualTo("APPROVED");
        String observed = db.jdbc.sql("SELECT observed_evidence_json FROM review_decision WHERE revision_id = :r")
                .param("r", s.revisionId()).query(String.class).single();
        assertThat(observed.toLowerCase()).contains("\"mlstatus\":\"pending\"").contains(s.mlAssessmentId().toString().toLowerCase());
        assertThat(db.jdbc.sql("SELECT risk_level FROM ml_assessment WHERE id = :id").param("id", s.mlAssessmentId()).query(String.class).single())
                .isEqualTo("ELEVATED");
    }

    @Test
    void aReadWithoutTheLockHintsIsNotBlockedUnderRcsi_whichIsWhyTheHintsAreMandatory() throws Exception {
        Submitted s = newSubmitted("revlock-nohint");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> db.inTx(() -> {
            RevisionLock.lock(db.jdbc, tenant, s.revisionId());
            locked.countDown();
            await(release);
            return null;
        }), pool);
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Integer plain = CompletableFuture.supplyAsync(() -> db.jdbc.sql("SELECT 1 FROM expense_revision WHERE tenant_id = :t AND id = :id")
                    .param("t", tenant).param("id", s.revisionId()).query(Integer.class).single(), pool).get(5, TimeUnit.SECONDS);
            assertThat(plain).as("plain RCSI read returns immediately from the row version").isEqualTo(1);
        } finally {
            release.countDown();
        }
        holder.get(10, TimeUnit.SECONDS);
    }

    @Test
    void reassessVsDecision_200Iterations_noDeadlock_oneActiveRow() throws Exception {
        runLockOrderExercise("reassess", 200);
    }

    @Test
    void retryVsDecision_200Iterations_noDeadlock_oneActiveRow() throws Exception {
        runLockOrderExercise("retry", 200);
    }

    /** Lock order revision -> ml_assessment -> expense -> inserts, exercised from both sides at once. */
    private void runLockOrderExercise(String mutation, int iterations) throws Exception {
        int deadlocks = 0;
        int decisionFirst = 0;
        for (int i = 0; i < iterations; i++) {
            Submitted s = newSubmitted("revlock-" + mutation + "-" + i);
            markMlFailed(s);
            Decision d = approve(s);
            CyclicBarrier start = new CyclicBarrier(2);
            CompletableFuture<Throwable> a = CompletableFuture.supplyAsync(() -> run(start, () -> decisions.decide(d)), pool);
            CompletableFuture<Throwable> b = CompletableFuture.supplyAsync(() -> run(start, () -> {
                if (mutation.equals("reassess")) {
                    ml.reassess(tenant, s.expenseId(), s.revisionId(), fx.id(), fx.id(), Fixtures.nowUtc(), 5, "corr-12345678");
                } else {
                    ml.retry(tenant, s.revisionId(), fx.id(), Fixtures.nowUtc(), 5, "corr-12345678");
                }
            }), pool);
            Throwable ea = a.get(60, TimeUnit.SECONDS);
            Throwable eb = b.get(60, TimeUnit.SECONDS);
            if (isDeadlock(ea) || isDeadlock(eb)) {
                deadlocks++;
            }
            assertThat(ea).as("decision, iteration %d", i).isNull();
            assertThat(eb).as("%s, iteration %d", mutation, i).isNull();

            assertThat(db.count("SELECT COUNT(*) FROM review_decision WHERE revision_id = '" + s.revisionId() + "'")).isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM ml_assessment WHERE revision_id = '" + s.revisionId() + "' AND is_active = 1")).isEqualTo(1);
            String observedId = db.jdbc.sql("SELECT JSON_VALUE(observed_evidence_json, '$.mlAssessmentId') FROM review_decision WHERE revision_id = :r")
                    .param("r", s.revisionId()).query(String.class).single();
            String observedStatus = db.jdbc.sql("SELECT JSON_VALUE(observed_evidence_json, '$.mlStatus') FROM review_decision WHERE revision_id = :r")
                    .param("r", s.revisionId()).query(String.class).single();
            // whichever transaction came second saw the other's committed state: decision-first observes FAILED, otherwise PENDING
            if ("FAILED".equals(observedStatus)) {
                decisionFirst++;
            }
            assertThat(observedStatus).isIn("FAILED", "PENDING");
            assertThat(observedId).isNotBlank();
        }
        assertThat(deadlocks).as("deadlock victims").isZero();
        System.out.printf("RevisionLockIT %s-vs-decision: %d iterations, deadlock victims=%d, decision-first=%d, %s-first=%d%n",
                mutation, iterations, deadlocks, decisionFirst, mutation, iterations - decisionFirst);
    }

    private Throwable run(CyclicBarrier start, Runnable work) {
        try {
            start.await(10, TimeUnit.SECONDS);
            db.inTx(() -> {
                work.run();
                return null;
            });
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    private static boolean isDeadlock(Throwable t) {
        for (; t != null; t = t.getCause()) {
            if (t instanceof SQLException e && e.getErrorCode() == 1205) {
                return true;
            }
        }
        return false;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
