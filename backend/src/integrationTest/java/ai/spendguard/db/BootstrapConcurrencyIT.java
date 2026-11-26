package ai.spendguard.db;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.identity.persistence.PlatformBootstrapRepository;
import ai.spendguard.identity.persistence.PlatformBootstrapRepository.Result;
import ai.spendguard.shared.db.Applock;
import ai.spendguard.support.Fixtures;
import ai.spendguard.support.TestDatabase;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** C1 (05 section 3.8): applock + READCOMMITTEDLOCK admin-exists check; 20 concurrent bootstraps create exactly one admin. */
class BootstrapConcurrencyIT {

    static TestDatabase db;
    static PlatformBootstrapRepository repo;
    static JdbcClient owner;
    static ExecutorService pool;

    @BeforeAll
    static void setUp() {
        db = TestDatabase.migrated("sg_bootstrap");
        db.assertRcsiOn();
        repo = new PlatformBootstrapRepository(db.jdbc, db.tx);
        owner = JdbcClient.create(TestDatabase.ownerPool(db.name)); // user_account rows are deleted by the owner between rounds only
        pool = Executors.newFixedThreadPool(24);
    }

    @AfterAll
    static void tearDown() {
        pool.shutdownNow();
    }

    @BeforeEach
    void clean() {
        owner.sql("DELETE FROM user_account").update();
    }

    private Result attempt(String correlationId, String email) {
        UUID id = UUID.randomUUID();
        return repo.bootstrap(id, email, email, "Platform Admin", "argon2id-placeholder", UUID.randomUUID(), correlationId, Fixtures.nowUtc());
    }

    @Test
    void twentyConcurrentRequests_rcsiOn_exactlyOneAdminIsCreated_repeated10Times() throws Exception {
        db.assertRcsiOn();
        for (int round = 0; round < 10; round++) {
            clean();
            String corr = "round-" + round + "-" + UUID.randomUUID();
            CyclicBarrier start = new CyclicBarrier(20);
            List<CompletableFuture<Result>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                int n = i;
                futures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    // distinct emails: the unique email index must not be what stops the second insert
                    return attempt(corr, "admin" + n + "@example.test");
                }, pool));
            }
            Map<Result, Integer> outcomes = new HashMap<>();
            for (CompletableFuture<Result> f : futures) {
                outcomes.merge(f.get(60, TimeUnit.SECONDS), 1, Integer::sum);
            }
            assertThat(outcomes).as("round %d", round).containsEntry(Result.CREATED, 1).containsEntry(Result.CLOSED, 19)
                    .doesNotContainKey(Result.BUSY);
            assertThat(db.count("SELECT COUNT(*) FROM user_account WHERE is_platform_admin = 1")).isEqualTo(1);
            assertThat(db.count("SELECT COUNT(*) FROM audit_event WHERE action = 'PLATFORM_BOOTSTRAPPED' AND correlation_id = '" + corr + "'"))
                    .as("exactly one PLATFORM_BOOTSTRAPPED audit event").isEqualTo(1);
        }
    }

    /**
     * Control experiment: the same writes WITHOUT the applock, only a plain check inside a transaction. Under RCSI both
     * transactions read "no admin" from their snapshot and both insert, which is why the applock is mandatory (C1).
     */
    @Test
    void controlWithoutApplock_twoTransactionsBothCreateAnAdmin() throws Exception {
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            int n = i;
            futures.add(CompletableFuture.runAsync(() -> db.inTx(() -> {
                int admins = db.jdbc.sql("SELECT COUNT(*) FROM user_account WHERE is_platform_admin = 1").query(Integer.class).single();
                assertThat(admins).isZero();
                try {
                    bothChecked.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                repo.insertAdminAndAudit(UUID.randomUUID(), "ctl" + n + "@example.test", "ctl" + n + "@example.test", "Admin",
                        "x", UUID.randomUUID(), "control-corr-" + n, Fixtures.nowUtc());
                return null;
            }), pool));
        }
        for (CompletableFuture<Void> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        assertThat(db.count("SELECT COUNT(*) FROM user_account WHERE is_platform_admin = 1"))
                .as("without the applock RCSI lets both through").isEqualTo(2);
    }

    @Test
    void whenTheApplockIsNotGrantedWithinTheTimeout_503BusyAndNothingIsWritten() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> db.inTx(() -> {
            assertThat(Applock.tryExclusive(db.jdbc, "spendguard:platform-bootstrap", 1000)).isTrue();
            held.countDown();
            try {
                release.await(40, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }), pool);
        try {
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            Result r = attempt("busy-corr-12345", "busy@example.test");
            long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0);
            assertThat(r).isEqualTo(Result.BUSY);
            assertThat(seconds).as("waited for the 10 s applock timeout").isBetween(9L, 20L);
        } finally {
            release.countDown();
        }
        holder.get(10, TimeUnit.SECONDS);
        assertThat(db.count("SELECT COUNT(*) FROM user_account")).isZero();
        assertThat(db.count("SELECT COUNT(*) FROM audit_event WHERE correlation_id = 'busy-corr-12345'")).isZero();
    }
}
