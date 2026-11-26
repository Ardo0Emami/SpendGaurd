package ai.spendguard.db;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.assessment.persistence.OutboxTaskRepository;
import ai.spendguard.assessment.persistence.OutboxTaskRepository.ClaimedTask;
import ai.spendguard.assessment.persistence.OutboxTaskRepository.ReapResult;
import ai.spendguard.support.Fixtures;
import ai.spendguard.support.TestDatabase;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * SG-002 / D2 gate: the production claim statement (UPDLOCK, READPAST, READCOMMITTEDLOCK) on SQL Server 2022 with
 * READ_COMMITTED_SNAPSHOT ON (12 section 5.2a). If READPAST were rejected under RCSI the fallback of 03 section 8.2 applies.
 */
class OutboxClaimIT {

    static TestDatabase db;
    static OutboxTaskRepository outbox;
    static Fixtures fx;
    static UUID tenant;
    static ExecutorService pool;

    @BeforeAll
    static void setUp() {
        db = TestDatabase.migrated("sg_outbox");
        db.assertRcsiOn();
        outbox = new OutboxTaskRepository(db.jdbc);
        fx = new Fixtures(db.jdbc);
        tenant = fx.tenant();
        pool = Executors.newFixedThreadPool(4);
    }

    @AfterAll
    static void tearDown() {
        pool.shutdownNow();
    }

    @BeforeEach
    void clean() {
        db.jdbc.sql("DELETE FROM outbox_task").update();
    }

    private static final LocalDateTime DUE = LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(5);

    private List<UUID> enqueueDue(int n) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID id = fx.id();
            // ordered, distinct due times so the claim order is deterministic
            outbox.enqueue(id, tenant, fx.id(), "ML_SCORE:" + id + ":0", DUE.plusNanos(i * 1_000_000L), 5, "corr-12345678");
            ids.add(id);
        }
        return ids;
    }

    private String status(UUID id) {
        return db.jdbc.sql("SELECT status FROM outbox_task WHERE id = :id").param("id", id).query(String.class).single();
    }

    @Test
    void rcsiIsOn() {
        db.assertRcsiOn();
    }

    @Test
    void productionClaimSqlExecutesUnderRcsi() {
        List<UUID> ids = enqueueDue(5);
        List<ClaimedTask> claimed = db.inTx(() -> outbox.claim(3, "worker-1", 60));
        assertThat(claimed).hasSize(3);
        assertThat(claimed).extracting(ClaimedTask::id).containsExactlyElementsOf(ids.subList(0, 3)); // oldest first
        assertThat(claimed).allSatisfy(c -> {
            assertThat(c.attempts()).isEqualTo(1);
            assertThat(c.tenantId()).isEqualTo(tenant);
        });
        assertThat(db.count("SELECT COUNT(*) FROM outbox_task WHERE status = 'IN_PROGRESS' AND locked_by = 'worker-1' AND locked_until > SYSUTCDATETIME()"))
                .isEqualTo(3);
        assertThat(db.count("SELECT COUNT(*) FROM outbox_task WHERE status = 'PENDING'")).isEqualTo(2);
    }

    @Test
    void onlyDuePendingRowsAreClaimed() {
        UUID due = enqueueDue(1).get(0);
        UUID future = fx.id();
        outbox.enqueue(future, tenant, fx.id(), "k-" + future, LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(1), 5, null);
        for (String status : List.of("IN_PROGRESS", "DONE", "DEAD")) {
            UUID id = fx.id();
            outbox.enqueue(id, tenant, fx.id(), "k-" + id, DUE, 5, null);
            db.jdbc.sql("UPDATE outbox_task SET status = :s WHERE id = :id").param("s", status).param("id", id).update();
        }
        List<ClaimedTask> claimed = db.inTx(() -> outbox.claim(10, "worker-1", 60));
        assertThat(claimed).extracting(ClaimedTask::id).containsExactly(due);
        assertThat(status(future)).isEqualTo("PENDING");
    }

    @Test
    void twoClaimersClaimDisjointSets_1000Iterations() throws Exception {
        int iterations = 1000;
        int total = 8;
        int batch = 4;
        for (int i = 0; i < iterations; i++) {
            clean();
            enqueueDue(total);
            CyclicBarrier start = new CyclicBarrier(2);
            CountDownLatch bothClaimed = new CountDownLatch(2);
            // Each transaction stays open until both have claimed: overlapping candidate sets, both holding UPDLOCKs.
            // Without READPAST the second claimer would block on the first one's locks and this latch would time out.
            Callable<Set<UUID>> a = claimer("worker-a", batch, start, bothClaimed);
            Callable<Set<UUID>> b = claimer("worker-b", batch, start, bothClaimed);
            Future<Set<UUID>> fa = pool.submit(a);
            Future<Set<UUID>> fb = pool.submit(b);
            Set<UUID> ca = fa.get(30, TimeUnit.SECONDS);
            Set<UUID> cb = fb.get(30, TimeUnit.SECONDS);

            Set<UUID> union = new HashSet<>(ca);
            union.addAll(cb);
            assertThat(union).as("iteration %d: claimed sets must be disjoint", i).hasSize(ca.size() + cb.size());
            assertThat(ca.size()).isBetween(1, batch);
            assertThat(cb.size()).isBetween(1, batch);
            // no lost rows: whatever the two skipped is still PENDING and claimable by a third claimer
            List<ClaimedTask> rest = db.inTx(() -> outbox.claim(total, "worker-c", 60));
            Set<UUID> all = new HashSet<>(union);
            rest.forEach(t -> assertThat(all.add(t.id())).as("row claimed twice").isTrue());
            assertThat(all).hasSize(total);
            if (i % 100 == 0) {
                assertThat(db.count("SELECT COUNT(*) FROM outbox_task WHERE status = 'IN_PROGRESS' AND attempts = 1")).isEqualTo(total);
            }
        }
    }

    private Callable<Set<UUID>> claimer(String worker, int batch, CyclicBarrier start, CountDownLatch bothClaimed) {
        return () -> db.inTx(() -> {
            try {
                start.await(10, TimeUnit.SECONDS);
                List<ClaimedTask> claimed = outbox.claim(batch, worker, 60);
                bothClaimed.countDown();
                assertThat(bothClaimed.await(10, TimeUnit.SECONDS))
                        .as("the other claimer must not block on rows locked by %s (READPAST)", worker).isTrue();
                Set<UUID> ids = new HashSet<>();
                claimed.forEach(c -> ids.add(c.id()));
                return ids;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void claimerHoldingItsTransactionOpenDoesNotBlockTheOtherOne() throws Exception {
        List<UUID> ids = enqueueDue(4);
        CountDownLatch aClaimed = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CompletableFuture<List<ClaimedTask>> a = CompletableFuture.supplyAsync(() -> db.inTx(() -> {
            List<ClaimedTask> claimed = outbox.claim(2, "worker-a", 60);
            aClaimed.countDown();
            try {
                releaseA.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return claimed;
        }), pool);
        try {
            assertThat(aClaimed.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            // A's transaction is still open (its two rows are UPDLOCKed): B must skip them, not wait.
            List<ClaimedTask> b = CompletableFuture.supplyAsync(() -> db.inTx(() -> outbox.claim(10, "worker-b", 60)), pool)
                    .get(10, TimeUnit.SECONDS);
            Duration took = Duration.ofNanos(System.nanoTime() - t0);
            assertThat(b).extracting(ClaimedTask::id).containsExactlyElementsOf(ids.subList(2, 4));
            assertThat(took).as("B returned while A still holds its locks").isLessThan(Duration.ofSeconds(5));
            assertThat(a.isDone()).isFalse();
        } finally {
            releaseA.countDown();
        }
        assertThat(a.get(10, TimeUnit.SECONDS)).extracting(ClaimedTask::id).containsExactlyElementsOf(ids.subList(0, 2));
    }

    @Test
    void reaperIsTheOnlyLeaseRecovery_resetsExpiredAndKillsExhausted() {
        UUID expired = enqueueDue(1).get(0);
        UUID exhausted = fx.id();
        outbox.enqueue(exhausted, tenant, fx.id(), "k-" + exhausted, DUE, 2, null);
        UUID live = fx.id();
        outbox.enqueue(live, tenant, fx.id(), "k-" + live, DUE, 5, null);
        db.inTx(() -> outbox.claim(10, "worker-1", 60)); // all three IN_PROGRESS, attempts 1
        db.jdbc.sql("UPDATE outbox_task SET attempts = 2 WHERE id = :id").param("id", exhausted).update();
        // an expired lease is NOT claimable (claim takes PENDING only)
        db.jdbc.sql("UPDATE outbox_task SET locked_until = DATEADD(SECOND, -1, SYSUTCDATETIME()) WHERE id IN (:a, :b)")
                .param("a", expired).param("b", exhausted).update();
        assertThat(db.inTx(() -> outbox.claim(10, "worker-2", 60))).isEmpty();

        ReapResult result = db.inTx(() -> outbox.reap());
        assertThat(result.requeued()).isEqualTo(1);
        assertThat(result.deadPayloadRefs()).hasSize(1);
        assertThat(status(expired)).isEqualTo("PENDING");
        assertThat(db.count("SELECT attempts FROM outbox_task WHERE id = '" + expired + "'")).as("attempts preserved").isEqualTo(1);
        assertThat(status(exhausted)).isEqualTo("DEAD");
        assertThat(db.jdbc.sql("SELECT last_error_code FROM outbox_task WHERE id = :id").param("id", exhausted).query(String.class).single())
                .isEqualTo("WORKER_ABANDONED");
        assertThat(status(live)).isEqualTo("IN_PROGRESS");
    }

    @Test
    void staleWorkerIsFenced_completionAffectsZeroRows() {
        UUID id = enqueueDue(1).get(0);
        List<ClaimedTask> first = db.inTx(() -> outbox.claim(1, "worker-1", 60));
        assertThat(first).hasSize(1);
        // worker-1 stalls; its lease expires; the reaper returns the task; worker-2 takes over
        db.jdbc.sql("UPDATE outbox_task SET locked_until = DATEADD(SECOND, -1, SYSUTCDATETIME()) WHERE id = :id").param("id", id).update();
        db.inTx(() -> outbox.reap());
        List<ClaimedTask> second = db.inTx(() -> outbox.claim(1, "worker-2", 60));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).attempts()).isEqualTo(2);

        assertThat(db.inTx(() -> outbox.completeFenced(id, first.get(0).attempts(), "worker-1")))
                .as("stale worker: 0 rows updated, result discarded").isFalse();
        assertThat(status(id)).isEqualTo("IN_PROGRESS");
        assertThat(db.inTx(() -> outbox.completeFenced(id, second.get(0).attempts(), "worker-2"))).isTrue();
        assertThat(status(id)).isEqualTo("DONE");
        // a late duplicate completion is also a no-op
        assertThat(db.inTx(() -> outbox.completeFenced(id, second.get(0).attempts(), "worker-2"))).isFalse();
    }
}
