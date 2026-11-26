package ai.spendguard.assessment.ml;

import ai.spendguard.assessment.persistence.OutboxTaskRepository;
import ai.spendguard.assessment.persistence.OutboxTaskRepository.ClaimedTask;
import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.db.RevisionLock;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.CorrelationIdFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The ML outbox worker (03 section 8, 08 section 6.2). Claim (short autocommit statement) -> build bundle (no tx) -> call the
 * ML service (no tx, no lock) -> one completion transaction that takes the revision lock FIRST, then the ml_assessment row, then
 * the fenced task update, the attempt row, the assessment update and the terminal audit event. Tenant status is deliberately
 * never checked: work accepted before a suspension completes (D15).
 */
@Component
public class OutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);

    private record Ctx(UUID assessmentId, UUID tenantId, UUID expenseId, UUID revisionId, int revisionNo, UUID modelId, String status,
                       String modelVersion, String modelSha, BigDecimal modelThreshold, String idempotencyKey, String correlationId) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final OutboxTaskRepository outbox;
    private final EvidenceBundleBuilder bundles;
    private final MlClient client;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final SpendGuardProperties.Outbox cfg;
    private final String workerId = "core-" + UUID.randomUUID().toString().substring(0, 8);
    private final ExecutorService executor;
    private final Semaphore permits;

    public OutboxWorker(JdbcClient jdbc, TransactionTemplate tx, OutboxTaskRepository outbox, EvidenceBundleBuilder bundles,
                        MlClient client, AuditService audit, IdGenerator ids, Clock clock, ObjectMapper mapper,
                        SpendGuardProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.outbox = outbox;
        this.bundles = bundles;
        this.client = client;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.mapper = mapper;
        this.cfg = props.outbox();
        this.executor = Executors.newFixedThreadPool(cfg.threads());
        this.permits = new Semaphore(cfg.threads());
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }

    /** One poll: claims up to min(batch, free workers) due tasks and processes them on the bounded executor (saturated = skip). */
    public synchronized List<Future<?>> poll() {
        int n = Math.min(cfg.batchSize(), permits.availablePermits());
        List<Future<?>> futures = new ArrayList<>();
        if (n <= 0) {
            return futures;
        }
        for (ClaimedTask t : outbox.claim(n, workerId, (int) cfg.lease().toSeconds())) {
            permits.acquireUninterruptibly();
            futures.add(executor.submit(() -> {
                try {
                    process(t);
                } catch (Throwable e) { // the lease expires and the reaper recovers the task
                    log.error("outbox task {} failed unexpectedly", t.id(), e);
                } finally {
                    permits.release();
                    MDC.remove(CorrelationIdFilter.MDC_KEY);
                }
            }));
        }
        return futures;
    }

    /** Synchronous variant (tests, demo seeding): returns once every claimed task finished. */
    public int pollAndWait() {
        List<Future<?>> fs = poll();
        for (Future<?> f : fs) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.ExecutionException e) {
                log.error("task execution failed", e);
            }
        }
        return fs.size();
    }

    // ------------------------------------------------------------------------------------------------ one task

    private void process(ClaimedTask task) {
        Ctx c = load(task.id());
        if (c == null) {
            outbox.completeFenced(task.id(), task.attempts(), workerId, "ASSESSMENT_NOT_FOUND");
            return;
        }
        if (c.correlationId() != null) {
            MDC.put(CorrelationIdFilter.MDC_KEY, c.correlationId());
        }
        if (!"PENDING".equals(c.status())) { // late duplicate delivery or superseded work: idempotent no-op
            outbox.completeFenced(task.id(), task.attempts(), workerId);
            return;
        }
        LocalDateTime started = Wire.utc(clock);
        if (c.modelId() == null) {
            complete(task, c, new MlClient.Failure("UNAVAILABLE", null, "NO_ACTIVE_MODEL", false, "UNAVAILABLE", 0), null, started);
            return;
        }
        var built = bundles.build(c.tenantId(), c.revisionId());
        if (built.isEmpty()) {
            complete(task, c, new MlClient.Failure("REJECTED", null, "INVALID_BUNDLE", false, "FAILED", 0), null, started);
            return;
        }
        MlClient.Result res = client.score(c.idempotencyKey() + ":" + task.attempts(), c.correlationId(), c.modelVersion(),
                c.modelSha(), built.get().json());
        if (res instanceof MlClient.Success s) {
            String bad = MlClient.validate(s.body(), c.modelVersion(), c.modelThreshold());
            if (bad != null) {
                res = new MlClient.Failure("ERROR", 200, bad, false, "FAILED", s.latencyMs());
            }
        }
        complete(task, c, res, built.get(), started);
    }

    private Ctx load(UUID taskId) {
        return jdbc.sql("""
                        SELECT a.id, a.tenant_id, a.expense_id, a.revision_id, r.revision_no, a.model_version_id, a.status,
                               mv.version, mv.sha256, mv.threshold, t.idempotency_key, t.correlation_id
                        FROM outbox_task t
                        JOIN ml_assessment a ON a.id = t.payload_ref AND a.tenant_id = t.tenant_id
                        JOIN expense_revision r ON r.tenant_id = a.tenant_id AND r.id = a.revision_id
                        LEFT JOIN model_version mv ON mv.id = a.model_version_id
                        WHERE t.id = :id
                        """)
                .param("id", taskId)
                .query((rs, n) -> new Ctx(Rows.uuid(rs, "id"), Rows.uuid(rs, "tenant_id"), Rows.uuid(rs, "expense_id"),
                        Rows.uuid(rs, "revision_id"), rs.getInt("revision_no"), Rows.uuid(rs, "model_version_id"), rs.getString("status"),
                        rs.getString("version"), rs.getString("sha256"), rs.getBigDecimal("threshold"),
                        rs.getString("idempotency_key"), rs.getString("correlation_id")))
                .optional().orElse(null);
    }

    /** The completion transaction (03 section 7.1 lock order: revision, ml_assessment, then task/attempt/assessment/audit). */
    private void complete(ClaimedTask task, Ctx c, MlClient.Result res, EvidenceBundleBuilder.Built bundle, LocalDateTime started) {
        tx.executeWithoutResult(ts -> {
            RevisionLock.lock(jdbc, c.tenantId(), c.revisionId());
            String current = jdbc.sql("SELECT status FROM ml_assessment WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id = :t AND id = :id")
                    .param("t", c.tenantId()).param("id", c.assessmentId()).query(String.class).single();
            LocalDateTime now = Wire.utc(clock);

            String terminal = null;      // terminal ml_assessment status, null = stays PENDING
            String errorCode = null;
            boolean fenced;
            if (res instanceof MlClient.Success) {
                fenced = outbox.completeFenced(task.id(), task.attempts(), workerId);
                terminal = "SUCCEEDED";
            } else {
                MlClient.Failure f = (MlClient.Failure) res;
                errorCode = f.code();
                boolean exhausted = f.transientError() && task.attempts() >= cfg.maxAttempts();
                if (f.transientError() && !exhausted) {
                    fenced = outbox.rescheduleFenced(task.id(), task.attempts(), workerId, now.plus(backoff(task.attempts())), errorCode);
                } else if (exhausted) {
                    fenced = outbox.deadFenced(task.id(), task.attempts(), workerId, errorCode);
                    terminal = f.terminalStatus();
                } else {
                    fenced = outbox.completeFenced(task.id(), task.attempts(), workerId, errorCode);
                    terminal = f.terminalStatus();
                }
            }
            if (!fenced) { // lease was taken over: this worker is stale, discard its result
                ts.setRollbackOnly();
                return;
            }
            int attemptNo = jdbc.sql("SELECT COALESCE(MAX(attempt_no), 0) + 1 FROM ml_inference_attempt WHERE tenant_id = :t AND ml_assessment_id = :a")
                    .param("t", c.tenantId()).param("a", c.assessmentId()).query(Integer.class).single();
            insertAttempt(c, attemptNo, res, started, now);
            if (!"PENDING".equals(current) || terminal == null) {
                return;
            }
            if (res instanceof MlClient.Success s) {
                succeed(c, s, bundle, now);
            } else {
                jdbc.sql("""
                                UPDATE ml_assessment SET status = :st, error_code = :code, completed_at = :now
                                WHERE tenant_id = :t AND id = :id AND status = 'PENDING'
                                """)
                        .param("st", terminal).param("code", errorCode).param("now", now).param("t", c.tenantId()).param("id", c.assessmentId()).update();
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("status", terminal);
            d.put("attemptNo", attemptNo);
            d.put("modelVersion", c.modelVersion());
            if (errorCode != null) {
                d.put("errorCode", errorCode);
            }
            audit.record(AuditEntry.system(c.tenantId(), "ML_ASSESSMENT", c.assessmentId(), "ML_ASSESSMENT_" + terminal)
                    .expense(c.expenseId(), c.revisionNo()).details(d));
        });
    }

    private void insertAttempt(Ctx c, int attemptNo, MlClient.Result res, LocalDateTime started, LocalDateTime now) {
        String outcome;
        Integer http;
        String code = null;
        int latency;
        Integer serviceLatency = null;
        if (res instanceof MlClient.Success s) {
            outcome = "SUCCEEDED";
            http = s.httpStatus();
            latency = s.latencyMs();
            serviceLatency = s.body().hasNonNull("serviceLatencyMs") ? s.body().get("serviceLatencyMs").asInt() : null;
        } else {
            MlClient.Failure f = (MlClient.Failure) res;
            outcome = f.outcome();
            http = f.httpStatus();
            code = f.code();
            latency = f.latencyMs();
        }
        jdbc.sql("""
                        INSERT INTO ml_inference_attempt (id, tenant_id, ml_assessment_id, attempt_no, model_version_id, outcome, http_status,
                                                          error_code, latency_ms, service_latency_ms, correlation_id, started_at, finished_at)
                        VALUES (:id, :t, :a, :no, :m, :o, :http, :code, :lat, :slat, :corr, :start, :fin)
                        """)
                .param("id", ids.newId()).param("t", c.tenantId()).param("a", c.assessmentId()).param("no", attemptNo)
                .param("m", c.modelId()).param("o", outcome).param("http", http).param("code", code).param("lat", latency)
                .param("slat", serviceLatency).param("corr", c.correlationId() == null ? "no-correlation-id" : c.correlationId())
                .param("start", started).param("fin", now).update();
    }

    private void succeed(Ctx c, MlClient.Success s, EvidenceBundleBuilder.Built bundle, LocalDateTime now) {
        JsonNode b = s.body();
        ObjectNode signals = mapper.createObjectNode();
        signals.set("signals", b.get("signals"));
        signals.put("scoreSemantics", b.path("scoreSemantics").asText(null));
        String serviceHash = b.path("evidenceHash").asText("");
        if (!serviceHash.equals(bundle.hash())) {
            log.warn("evidence hash differs between core ({}) and ml service ({}) for assessment {}", bundle.hash(), serviceHash, c.assessmentId());
        }
        jdbc.sql("""
                        UPDATE ml_assessment
                        SET status = 'SUCCEEDED', score = :score, threshold = :thr, risk_level = :risk, qualifiers_json = :q,
                            features_json = :f, feature_schema_version = :fs, signals_json = :sig, evidence_hash = :h,
                            latency_ms = :lat, error_code = NULL, completed_at = :now
                        WHERE tenant_id = :t AND id = :id AND status = 'PENDING'
                        """)
                .param("score", b.get("score").decimalValue().setScale(6, RoundingMode.HALF_EVEN))
                .param("thr", b.get("threshold").decimalValue().setScale(6, RoundingMode.HALF_EVEN))
                .param("risk", b.get("riskLevel").asText()).param("q", b.get("qualifiers").toString())
                .param("f", b.get("features").toString()).param("fs", b.path("featureSchema").asText("fs-v1"))
                .param("sig", signals.toString()).param("h", bundle.hash()).param("lat", s.latencyMs()).param("now", now)
                .param("t", c.tenantId()).param("id", c.assessmentId()).update();
    }

    /** {@code min(cap, base * 3^(attempt-1))} with +-20 % jitter (08 section 6.2). */
    Duration backoff(int attempt) {
        double ms = Math.min(cfg.backoffCap().toMillis(), cfg.backoffBase().toMillis() * Math.pow(3, attempt - 1));
        return Duration.ofMillis((long) (ms * (0.8 + 0.4 * ThreadLocalRandom.current().nextDouble())));
    }

    // ------------------------------------------------------------------------------------------------ reaper

    /**
     * The sole lease-recovery path (03 section 8.4). Expired leases return to PENDING (attempts preserved) or, at max attempts,
     * become DEAD / WORKER_ABANDONED; the matching PENDING ml_assessment then moves to UNAVAILABLE under the revision lock.
     * The second step is driven by the DEAD tasks themselves, so a crash between the two steps is repaired by the next run.
     */
    public int reapOnce() {
        int requeued = outbox.reap().requeued();
        record Abandoned(UUID id, UUID tenantId, UUID expenseId, UUID revisionId, int revisionNo) {}
        List<Abandoned> dead = jdbc.sql("""
                        SELECT a.id, a.tenant_id, a.expense_id, a.revision_id, r.revision_no
                        FROM outbox_task t
                        JOIN ml_assessment a ON a.id = t.payload_ref AND a.tenant_id = t.tenant_id
                        JOIN expense_revision r ON r.tenant_id = a.tenant_id AND r.id = a.revision_id
                        WHERE t.status = 'DEAD' AND t.last_error_code = 'WORKER_ABANDONED' AND a.status = 'PENDING'
                          AND t.idempotency_key = CONCAT('ML_SCORE:', LOWER(CONVERT(VARCHAR(36), a.id)), ':', a.generation)
                        """)
                .query((rs, n) -> new Abandoned(Rows.uuid(rs, "id"), Rows.uuid(rs, "tenant_id"), Rows.uuid(rs, "expense_id"),
                        Rows.uuid(rs, "revision_id"), rs.getInt("revision_no")))
                .list();
        for (Abandoned a : dead) {
            tx.executeWithoutResult(ts -> {
                RevisionLock.lock(jdbc, a.tenantId(), a.revisionId());
                jdbc.sql("SELECT id FROM ml_assessment WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id = :t AND id = :id")
                        .param("t", a.tenantId()).param("id", a.id()).query(String.class).optional();
                int n = jdbc.sql("""
                                UPDATE ml_assessment SET status = 'UNAVAILABLE', error_code = 'WORKER_ABANDONED', completed_at = :now
                                WHERE tenant_id = :t AND id = :id AND status = 'PENDING'
                                """).param("now", Wire.utc(clock)).param("t", a.tenantId()).param("id", a.id()).update();
                if (n == 1) {
                    audit.record(AuditEntry.system(a.tenantId(), "ML_ASSESSMENT", a.id(), "ML_ASSESSMENT_UNAVAILABLE")
                            .expense(a.expenseId(), a.revisionNo()).details(Map.of("status", "UNAVAILABLE", "errorCode", "WORKER_ABANDONED")));
                }
            });
        }
        return requeued + dead.size();
    }
}
