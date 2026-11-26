package ai.spendguard.explanation.service;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * In-memory limits (09 section 9): per user and per tenant sliding one-minute windows and a global provider concurrency semaphore.
 * shortcut: single instance only; multi-instance needs DB-backed limits (O-3).
 */
@Component
public class ExplanationRateLimiter {

    private final Clock clock;
    private final ExplanationSettings.Limits limits;
    private final Semaphore concurrency;
    private final Map<String, Deque<Long>> windows = new ConcurrentHashMap<>();

    public ExplanationRateLimiter(Clock clock, ExplanationSettings settings) {
        this.clock = clock;
        this.limits = settings.limits();
        this.concurrency = new Semaphore(limits.concurrency());
    }

    /** Consumes one request from the user and tenant windows; false (nothing consumed) when either is exhausted. */
    public synchronized boolean tryAcquireRequest(String tenantId, String userId) {
        long now = clock.millis();
        Deque<Long> u = window("u:" + userId, now);
        Deque<Long> t = window("t:" + tenantId, now);
        if (u.size() >= limits.userPerMinute() || t.size() >= limits.tenantPerMinute()) {
            return false;
        }
        u.addLast(now);
        t.addLast(now);
        return true;
    }

    private Deque<Long> window(String key, long now) {
        Deque<Long> d = windows.computeIfAbsent(key, k -> new ArrayDeque<>());
        while (!d.isEmpty() && now - d.peekFirst() >= 60_000) {
            d.removeFirst();
        }
        return d;
    }

    /** Provider concurrency slot, waiting at most the configured time. */
    public boolean tryAcquireConcurrency() throws InterruptedException {
        return concurrency.tryAcquire(limits.concurrencyWait().toMillis(), TimeUnit.MILLISECONDS);
    }

    public void releaseConcurrency() {
        concurrency.release();
    }
}
