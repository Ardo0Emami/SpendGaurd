package ai.spendguard.db;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.assessment.persistence.DuplicateCheckRepository;
import ai.spendguard.assessment.persistence.DuplicateCheckRepository.MatchKey;
import ai.spendguard.shared.db.Applock;
import ai.spendguard.support.Fixtures;
import ai.spendguard.support.TestDatabase;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 06 section 11.6: an applock on the match key serializes simultaneous identical submissions; only the later one is flagged. */
class DuplicateApplockIT {

    static TestDatabase db;
    static Fixtures fx;
    static DuplicateCheckRepository dup;
    static ExecutorService pool;
    static UUID tenant;
    static UUID employee;

    @BeforeAll
    static void setUp() {
        db = TestDatabase.migrated("sg_dup");
        db.assertRcsiOn();
        fx = new Fixtures(db.jdbc);
        dup = new DuplicateCheckRepository(db.jdbc);
        pool = Executors.newFixedThreadPool(4);
        tenant = fx.tenant();
        employee = fx.membership(tenant, fx.user("alice"));
    }

    @AfterAll
    static void tearDown() {
        pool.shutdownNow();
    }

    record Outcome(String status, long committedAtNanos) {}

    private MatchKey key(String merchant) {
        return new MatchKey(tenant, employee, merchant, "HOTEL", LocalDate.of(2026, 11, 20), "CAD", new BigDecimal("120.00"));
    }

    /** One submission transaction: [applock] -> match query -> (optional pause) -> insert frozen revision + duplicate assessment -> commit. */
    private Callable<Outcome> submission(MatchKey key, boolean useApplock, CyclicBarrier start, CyclicBarrier betweenCheckAndInsert) {
        return () -> {
            start.await(10, TimeUnit.SECONDS);
            String status = db.inTx(() -> {
                if (useApplock) {
                    assertThat(dup.lockKey(key.hash())).as("applock granted").isTrue();
                }
                boolean match = !dup.findExactMatches(key, UUID.randomUUID()).isEmpty();
                if (betweenCheckAndInsert != null) {
                    try {
                        betweenCheckAndInsert.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
                String s = match ? "POSSIBLE_DUPLICATE" : "NO_MATCH";
                fx.submittedExpense(tenant, employee, key.merchantNormalized(), key.transactionDate(), key.amount(), s);
                return s;
            });
            return new Outcome(status, System.nanoTime());
        };
    }

    @Test
    void twoSimultaneousIdenticalSubmissions_exactlyOneFlagged_theLaterCommitter_50Iterations() throws Exception {
        db.assertRcsiOn();
        for (int i = 0; i < 50; i++) {
            MatchKey key = key("hilton-toronto-" + i);
            CyclicBarrier start = new CyclicBarrier(2);
            CompletableFuture<Outcome> a = CompletableFuture.supplyAsync(() -> call(submission(key, true, start, null)), pool);
            CompletableFuture<Outcome> b = CompletableFuture.supplyAsync(() -> call(submission(key, true, start, null)), pool);
            Outcome oa = a.get(60, TimeUnit.SECONDS);
            Outcome ob = b.get(60, TimeUnit.SECONDS);

            assertThat(java.util.List.of(oa.status(), ob.status())).as("iteration %d", i)
                    .containsExactlyInAnyOrder("NO_MATCH", "POSSIBLE_DUPLICATE");
            Outcome flagged = oa.status().equals("POSSIBLE_DUPLICATE") ? oa : ob;
            Outcome first = flagged == oa ? ob : oa;
            assertThat(flagged.committedAtNanos()).as("only the later submission is flagged").isGreaterThan(first.committedAtNanos());
        }
    }

    /** Control: without the applock both transactions query before either commits, so both report NO_MATCH under RCSI. */
    @Test
    void controlWithoutApplock_bothSubmissionsMissEachOther() throws Exception {
        MatchKey key = key("control-no-lock");
        CyclicBarrier start = new CyclicBarrier(2);
        CyclicBarrier betweenCheckAndInsert = new CyclicBarrier(2);
        CompletableFuture<Outcome> a = CompletableFuture.supplyAsync(() -> call(submission(key, false, start, betweenCheckAndInsert)), pool);
        CompletableFuture<Outcome> b = CompletableFuture.supplyAsync(() -> call(submission(key, false, start, betweenCheckAndInsert)), pool);
        assertThat(a.get(30, TimeUnit.SECONDS).status()).isEqualTo("NO_MATCH");
        assertThat(b.get(30, TimeUnit.SECONDS).status()).isEqualTo("NO_MATCH");
    }

    @Test
    void differentKeysAreNotSerialized() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MatchKey blocked = key("key-held");
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> db.inTx(() -> {
            assertThat(dup.lockKey(blocked.hash())).isTrue();
            held.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }), pool);
        try {
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
            Boolean other = CompletableFuture.supplyAsync(() -> db.inTx(() -> dup.lockKey(key("key-other").hash())), pool)
                    .get(5, TimeUnit.SECONDS);
            assertThat(other).as("a different match key is granted immediately").isTrue();
            // while the same key would wait (probe with a short timeout so the test stays fast)
            Boolean same = CompletableFuture.supplyAsync(() -> db.inTx(() -> Applock.tryExclusive(db.jdbc, "dup:" + blocked.hash(), 300)), pool)
                    .get(10, TimeUnit.SECONDS);
            assertThat(same).as("the same key is not granted while held").isFalse();
        } finally {
            release.countDown();
        }
        holder.get(10, TimeUnit.SECONDS);
    }

    @Test
    void matchKeyHashIsStableAndSensitiveToEveryComponent() {
        MatchKey base = key("a");
        assertThat(base.hash()).hasSize(64).isEqualTo(key("a").hash());
        assertThat(base.hash()).isNotEqualTo(key("b").hash());
        assertThat(new MatchKey(tenant, employee, "a", "HOTEL", LocalDate.of(2026, 11, 20), "CAD", new BigDecimal("120.0000")).hash())
                .as("amount is hashed at scale 4").isEqualTo(base.hash());
        assertThat(new MatchKey(tenant, employee, "a", "HOTEL", LocalDate.of(2026, 11, 21), "CAD", new BigDecimal("120.00")).hash())
                .isNotEqualTo(base.hash());
    }

    private static <T> T call(Callable<T> c) {
        try {
            return c.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
