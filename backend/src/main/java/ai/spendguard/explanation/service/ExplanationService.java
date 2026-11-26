package ai.spendguard.explanation.service;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.explanation.core.EvidenceInput;
import ai.spendguard.explanation.core.FactRenderer;
import ai.spendguard.explanation.core.PromptBuilder;
import ai.spendguard.explanation.core.Resources;
import ai.spendguard.explanation.core.Rules;
import ai.spendguard.explanation.core.Snapshot;
import ai.spendguard.explanation.core.SnapshotBuilder;
import ai.spendguard.explanation.gate.OutputValidator;
import ai.spendguard.explanation.provider.ClaudeExplanationProvider;
import ai.spendguard.explanation.provider.DisabledProvider;
import ai.spendguard.explanation.provider.ExplanationProvider;
import ai.spendguard.explanation.provider.ExplanationProvider.ProviderException;
import ai.spendguard.explanation.provider.ExplanationProvider.ProviderRequest;
import ai.spendguard.explanation.provider.ExplanationProvider.ProviderResult;
import ai.spendguard.explanation.provider.FakeExplanationProvider;
import ai.spendguard.explanation.service.ExplanationRepository.Access;
import ai.spendguard.explanation.service.ExplanationRepository.RevisionRow;
import ai.spendguard.explanation.service.ExplanationRepository.Row;
import ai.spendguard.explanation.service.ExplanationRepository.Scope;
import ai.spendguard.shared.config.SpendGuardProperties;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Explanation use cases (09 sections 2, 8, 9): snapshot, cache, in-process single-flight, rate limits, provider call without any database
 * lock, gate, final transaction with access re-check (D15). Rows are insert-only; currentness is derived on read (D4). No idempotency key.
 */
@Service
public class ExplanationService {

    private static final Logger LOG = LoggerFactory.getLogger(ExplanationService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record Outcome(Row row, boolean created) {}

    /** Derived read-side state of a row (D4). */
    public record Derived(boolean current, boolean stale, String staleReason) {}

    private record Flight(Outcome outcome, ApiException toCaller) {}

    private final ExplanationRepository repo;
    private final Authorizer authz;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final ExplanationRateLimiter limiter;
    private final ExplanationSettings settings;
    private final SpendGuardProperties props;
    private final FakeExplanationProvider fake;
    private final DisabledProvider disabled;
    private final ClaudeExplanationProvider claude;
    private final SnapshotBuilder snapshots = new SnapshotBuilder();
    private final PromptBuilder prompts = new PromptBuilder();
    private final OutputValidator validator = new OutputValidator();
    private final FactRenderer facts = new FactRenderer();
    private final Map<String, CompletableFuture<Flight>> inFlight = new ConcurrentHashMap<>();

    ExplanationService(ExplanationRepository repo, Authorizer authz, AuditService audit, IdGenerator ids, Clock clock, TransactionTemplate tx,
                       ExplanationRateLimiter limiter, ExplanationSettings settings, SpendGuardProperties props,
                       FakeExplanationProvider fake, DisabledProvider disabled, ClaudeExplanationProvider claude) {
        this.repo = repo;
        this.authz = authz;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.tx = tx;
        this.limiter = limiter;
        this.settings = settings;
        this.props = props;
        this.fake = fake;
        this.disabled = disabled;
        this.claude = claude;
    }

    // ------------------------------------------------------------ lookups

    private static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }

    private Scope scope(TenantContext ctx, UUID expenseId) {
        return repo.scope(ctx.tenantId(), expenseId).orElseThrow(ExplanationService::notFound);
    }

    private RevisionRow revision(TenantContext ctx, UUID expenseId, int revisionNo) {
        return repo.revision(ctx.tenantId(), expenseId, revisionNo).orElseThrow(ExplanationService::notFound);
    }

    private Snapshot liveSnapshot(UUID tenantId, UUID expenseId, RevisionRow rev) {
        return snapshots.build(repo.loadEvidence(tenantId, expenseId, rev));
    }

    // ------------------------------------------------------ evidence summary

    public List<FactRenderer.SummaryItem> evidenceSummary(UUID expenseId, int revisionNo) {
        TenantContext ctx = TenantContext.current();
        Scope sc = scope(ctx, expenseId);
        RevisionRow rev = revision(ctx, expenseId, revisionNo);
        authz.require(Permission.EVIDENCE_READ);
        Authorizer.assertNotOwnExpense(ctx.userId(), sc.ownerUserId());
        return facts.summary(liveSnapshot(ctx.tenantId(), expenseId, rev));
    }

    // ------------------------------------------------------------------ reads

    public List<Row> list(UUID expenseId, int revisionNo) {
        TenantContext ctx = TenantContext.current();
        Scope sc = scope(ctx, expenseId);
        revision(ctx, expenseId, revisionNo);
        authz.require(Permission.EXPLANATION_READ);
        Authorizer.assertNotOwnExpense(ctx.userId(), sc.ownerUserId());
        return repo.list(ctx.tenantId(), expenseId, revisionNo);
    }

    public Row get(UUID explanationId) {
        TenantContext ctx = TenantContext.current();
        Row r = repo.get(ctx.tenantId(), explanationId).orElseThrow(ExplanationService::notFound);
        Scope sc = scope(ctx, r.expenseId());
        authz.require(Permission.EXPLANATION_READ);
        Authorizer.assertNotOwnExpense(ctx.userId(), sc.ownerUserId());
        return r;
    }

    /** The derived current explanation of the revision, if any (404 otherwise). */
    public Row current(UUID expenseId, int revisionNo) {
        List<Row> rows = list(expenseId, revisionNo);
        TenantContext ctx = TenantContext.current();
        Map<Integer, String> hashes = new HashMap<>();
        return rows.stream().filter(r -> derive(ctx.tenantId(), r, scope(ctx, expenseId), hashes).current()).findFirst()
                .orElseThrow(ExplanationService::notFound);
    }

    /** D4: current = GENERATED and latest GENERATED of the latest submitted revision and its hash equals the live recomputed hash. */
    public Derived derive(UUID tenantId, Row r, Scope sc, Map<Integer, String> liveHashByRevision) {
        if (!"GENERATED".equals(r.status())) {
            return new Derived(false, false, null);
        }
        if (sc.lastSubmittedRevisionNo() == null || r.revisionNo() != sc.lastSubmittedRevisionNo()) {
            return new Derived(false, true, "REVISION_SUPERSEDED");
        }
        String live = liveHashByRevision.computeIfAbsent(r.revisionNo(), n -> {
            RevisionRow rev = repo.revision(tenantId, r.expenseId(), n).orElse(null);
            return rev == null ? "" : liveSnapshot(tenantId, r.expenseId(), rev).hash();
        });
        if (!live.equals(r.snapshotHash())) {
            return new Derived(false, true, "EVIDENCE_CHANGED");
        }
        boolean latest = repo.latestGenerated(tenantId, r.expenseId(), r.revisionNo()).map(l -> l.id().equals(r.id())).orElse(false);
        return new Derived(latest, !latest, null);
    }

    public Derived derive(Row r, Map<Integer, String> cache) {
        TenantContext ctx = TenantContext.current();
        return derive(ctx.tenantId(), r, scope(ctx, r.expenseId()), cache);
    }

    // ---------------------------------------------------------------- request

    public Outcome request(UUID expenseId, int revisionNo) {
        TenantContext ctx = TenantContext.current();
        Scope sc = scope(ctx, expenseId);
        authz.require(Permission.EXPLANATION_GENERATE);
        Authorizer.assertNotOwnExpense(ctx.userId(), sc.ownerUserId());
        RevisionRow rev = revision(ctx, expenseId, revisionNo);
        if (sc.lastSubmittedRevisionNo() == null || sc.lastSubmittedRevisionNo() != revisionNo) {
            throw new ApiException(ErrorCode.REVISION_NOT_CURRENT, "Explanations can only be requested for the latest submitted revision.");
        }
        UUID tenantId = ctx.tenantId();
        ExplanationProvider selected = selected();
        Snapshot snap;
        try {
            snap = liveSnapshot(tenantId, expenseId, rev);
        } catch (RuntimeException e) {
            LOG.warn("snapshot build failed expenseId={} revisionNo={}", expenseId, revisionNo);
            return unavailableWithoutSnapshot(ctx, expenseId, rev, selected, "SNAPSHOT_BUILD_FAILED");
        }
        boolean permitted = !"claude".equals(selected.id()) || settings.claude().allowedTenantSlugs().contains(repo.tenantSlug(tenantId));
        if (!permitted || "disabled".equals(selected.id())) {
            return noCall(ctx, expenseId, rev, snap, permitted ? "PROVIDER_DISABLED" : "PROVIDER_NOT_PERMITTED_FOR_TENANT");
        }
        String model = selected.configuredModel();
        var cached = repo.findCached(tenantId, expenseId, revisionNo, snap.hash(), Resources.PROMPT_VERSION, selected.id(), model);
        if (cached.isPresent()) {
            return new Outcome(cached.get(), false);
        }
        String key = String.join("|", tenantId.toString(), expenseId.toString(), String.valueOf(revisionNo), snap.hash(),
                Resources.PROMPT_VERSION, selected.id(), String.valueOf(model));
        CompletableFuture<Flight> mine = new CompletableFuture<>();
        CompletableFuture<Flight> existing = inFlight.putIfAbsent(key, mine);
        if (existing != null) {
            return await(existing);
        }
        try {
            Flight f = lead(ctx, expenseId, rev, snap, selected);
            mine.complete(f);
            if (f.toCaller() != null) {
                throw f.toCaller();
            }
            return f.outcome();
        } catch (ApiException e) {
            mine.completeExceptionally(e);
            throw e;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    private Outcome await(CompletableFuture<Flight> f) {
        try {
            Flight r = f.get(props.explanation().deadline().toMillis(), TimeUnit.MILLISECONDS);
            return new Outcome(r.outcome().row(), false);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ApiException a) {
                throw a;
            }
            throw new ApiException(ErrorCode.INTERNAL_ERROR, "The explanation could not be generated.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(ErrorCode.INTERNAL_ERROR, "The request was interrupted.");
        } catch (TimeoutException e) {
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "The explanation is still being generated.").retryAfter(5);
        }
    }

    private ExplanationProvider selected() {
        return switch (props.llm().provider()) {
            case "claude" -> claude;
            case "disabled" -> disabled;
            default -> fake;
        };
    }

    // ------------------------------------------------------------ the leader

    private Flight lead(TenantContext ctx, UUID expenseId, RevisionRow rev, Snapshot snap, ExplanationProvider provider) {
        UUID tenantId = ctx.tenantId();
        enforceLimits(ctx, expenseId, rev);
        UUID explId = ids.newId();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("provider", provider.id());
        d.put("promptVersion", Resources.PROMPT_VERSION);
        d.put("snapshotHash", snap.hash());
        audit.record(AuditEntry.user(tenantId, ctx.userId(), "EXPLANATION", explId, "EXPLANATION_REQUESTED")
                .expense(expenseId, rev.revisionNo()).details(d));

        ProviderResult result = null;
        String failure = null;
        long t0 = clock.millis();
        boolean slot = false;
        try {
            slot = limiter.tryAcquireConcurrency();
            if (!slot) {
                throw new ApiException(ErrorCode.EXPLANATION_RATE_LIMITED, "Too many explanations are being generated. Try again shortly.")
                        .retryAfter(5);
            }
            ProviderRequest req = prompts.build(snap, props.explanation().deadline());
            result = provider.generate(req);
        } catch (ProviderException e) {
            failure = e.reason();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = "PROVIDER_ERROR";
        } finally {
            if (slot) {
                limiter.releaseConcurrency();
            }
        }
        long latency = result != null ? result.latencyMs() : clock.millis() - t0;
        Row row;
        if (failure != null) {
            row = base(ctx, explId, expenseId, rev, snap, provider.id(), provider.configuredModel(), "UNAVAILABLE", List.of(failure), null, null,
                    (int) latency, null, null);
        } else {
            OutputValidator.Report rep = validator.validate(snap, result.toolInputJson(), result.stopReason());
            String report = report(rep);
            String raw = result.toolInputJson() != null && isObject(result.toolInputJson()) ? result.toolInputJson() : null;
            row = base(ctx, explId, expenseId, rev, snap, provider.id(), result.modelId(), rep.passed() ? "GENERATED" : "WITHHELD", rep.reasons(),
                    rep.passed() || raw != null ? raw : null, report, (int) latency, result.inputTokens(), result.outputTokens());
            rep.reasons().forEach(r -> LOG.info("gate failure reason={} provider={}", r, provider.id()));
        }
        // final transaction (D15): short, no external IO, access re-checked before the insert
        Access[] access = new Access[1];
        Row[] stored = new Row[1];
        Row candidate = row;
        tx.executeWithoutResult(s -> {
            access[0] = repo.recheckAccess(tenantId, ctx.membershipId(), Permission.EXPLANATION_GENERATE);
            Row toStore = access[0] == Access.OK ? candidate
                    : base(ctx, candidate.id(), expenseId, rev, snap, provider.id(), null, "UNAVAILABLE", List.of("ACCESS_REVOKED_DURING_GENERATION"),
                            null, null, candidate.latencyMs(), null, null);
            repo.insert(toStore);
            stored[0] = toStore;
            auditOutcome(ctx, toStore);
        });
        LOG.info("explanation id={} snapshotHash={} promptVersion={} provider={} modelId={} status={} reasons={} inputTokens={} outputTokens={} latencyMs={}",
                stored[0].id(), stored[0].snapshotHash(), stored[0].promptVersion(), stored[0].provider(), stored[0].modelId(),
                stored[0].status(), stored[0].reasonsJson(), stored[0].inputTokens(), stored[0].outputTokens(), stored[0].latencyMs());
        Outcome out = new Outcome(stored[0], true);
        return switch (access[0]) {
            case OK -> new Flight(out, null);
            case TENANT_NOT_ACTIVE -> new Flight(out, new ApiException(ErrorCode.TENANT_SUSPENDED, "The tenant is suspended."));
            case MEMBERSHIP_GONE -> new Flight(out, notFound());
            case PERMISSION_LOST -> new Flight(out, new ApiException(ErrorCode.ACCESS_DENIED, "You do not have permission to perform this action."));
        };
    }

    private void enforceLimits(TenantContext ctx, UUID expenseId, RevisionRow rev) {
        LocalDateTime dayStart = Wire.utc(clock).toLocalDate().atStartOfDay();
        if (repo.tokensSince(ctx.tenantId(), dayStart) >= settings.limits().dailyTokenBudget()) {
            deny(ctx, expenseId, rev, "EXPLANATION_BUDGET_EXCEEDED");
            throw new ApiException(ErrorCode.EXPLANATION_BUDGET_EXCEEDED, "The daily explanation budget of this tenant is used up.").retryAfter(3600);
        }
        if (!limiter.tryAcquireRequest(ctx.tenantId().toString(), ctx.userId().toString())) {
            deny(ctx, expenseId, rev, "EXPLANATION_RATE_LIMITED");
            throw new ApiException(ErrorCode.EXPLANATION_RATE_LIMITED, "Too many explanation requests. Try again shortly.").retryAfter(30);
        }
    }

    private void deny(TenantContext ctx, UUID expenseId, RevisionRow rev, String reason) {
        audit.recordIndependent(AuditEntry.system(ctx.tenantId(), "EXPLANATION", ids.newId(), "EXPLANATION_REQUEST_DENIED")
                .expense(expenseId, rev.revisionNo()).outcome(AuditEntry.Outcome.DENIED).details(Map.of("reason", reason)));
    }

    // --------------------------------------------------------- row builders

    private Row base(TenantContext ctx, UUID id, UUID expenseId, RevisionRow rev, Snapshot snap, String provider, String model, String status,
                     List<String> reasons, String output, String report, Integer latency, Integer inTok, Integer outTok) {
        return new Row(id, ctx.tenantId(), expenseId, rev.id(), rev.revisionNo(), status, snap.canonicalJson(), snap.hash(), Resources.PROMPT_VERSION,
                Resources.TEMPLATE_VERSION, Resources.get().sha256(), provider, model, output, report, json(reasons),
                "GENERATED".equals(status) ? null : reasons.get(0), latency, inTok, outTok, ctx.membershipId(), Wire.utc(clock));
    }

    /** Provider never contacted (disabled, tenant not permitted): still one audited UNAVAILABLE row, no limits consumed, no cache. */
    private Outcome noCall(TenantContext ctx, UUID expenseId, RevisionRow rev, Snapshot snap, String reason) {
        UUID id = ids.newId();
        audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPLANATION", id, "EXPLANATION_REQUESTED").expense(expenseId, rev.revisionNo())
                .details(Map.of("provider", "disabled", "promptVersion", Resources.PROMPT_VERSION, "snapshotHash", snap.hash())));
        Row row = base(ctx, id, expenseId, rev, snap, "disabled", null, "UNAVAILABLE", List.of(reason), null, null, 0, null, null);
        persistWithAudit(ctx, row);
        return new Outcome(row, true);
    }

    private Outcome unavailableWithoutSnapshot(TenantContext ctx, UUID expenseId, RevisionRow rev, ExplanationProvider p, String reason) {
        Snapshot empty = new Snapshot(MAPPER.createObjectNode());
        UUID id = ids.newId();
        Row r = new Row(id, ctx.tenantId(), expenseId, rev.id(), rev.revisionNo(), "UNAVAILABLE", "{}", "0".repeat(64), Resources.PROMPT_VERSION,
                Resources.TEMPLATE_VERSION, Resources.get().sha256(), p.id(), null, null, null, json(List.of(reason)), reason, 0, null, null,
                ctx.membershipId(), Wire.utc(clock));
        audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPLANATION", id, "EXPLANATION_REQUESTED").expense(expenseId, rev.revisionNo())
                .details(Map.of("provider", p.id(), "promptVersion", Resources.PROMPT_VERSION)));
        persistWithAudit(ctx, r);
        return new Outcome(r, true);
    }

    private void persistWithAudit(TenantContext ctx, Row row) {
        tx.executeWithoutResult(s -> {
            repo.insert(row);
            auditOutcome(ctx, row);
        });
    }

    private void auditOutcome(TenantContext ctx, Row r) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("status", r.status());
        d.put("provider", r.provider());
        d.put("modelId", r.modelId());
        d.put("promptVersion", r.promptVersion());
        d.put("templateVersion", r.templateVersion());
        d.put("snapshotHash", r.snapshotHash());
        d.put("reasons", reasonsOf(r));
        d.put("inputTokens", r.inputTokens());
        d.put("outputTokens", r.outputTokens());
        audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPLANATION", r.id(), "EXPLANATION_" + r.status())
                .expense(r.expenseId(), r.revisionNo()).details(d));
    }

    // ------------------------------------------------------------- helpers

    static List<String> reasonsOf(Row r) {
        List<String> out = new ArrayList<>();
        if (r.reasonsJson() != null) {
            try {
                MAPPER.readTree(r.reasonsJson()).forEach(x -> out.add(x.asText()));
            } catch (java.io.IOException e) {
                // stored by this class: cannot happen
            }
        }
        return out;
    }

    private static String json(Object o) {
        try {
            return MAPPER.writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isObject(String s) {
        try {
            return MAPPER.readTree(s).isObject();
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static String report(OutputValidator.Report rep) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("passed", rep.passed());
        ArrayNode a = n.putArray("checks");
        rep.checks().forEach(c -> a.addObject().put("id", c.id()).put("passed", c.passed()).put("detail", c.detail()));
        return n.toString();
    }

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record FindingView(String type, String priority, List<String> evidenceRefs, String fact, String note) {}

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record CheckView(String code, List<String> refs, String note, String text) {}

    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
    public record LimitationView(String code, String text) {}

    /** Findings of a stored GENERATED row with server-rendered facts, ordered by priority then evidence order (10 section 4.4). */
    List<FindingView> findings(Row r) {
        Snapshot snap = Snapshot.parse(r.snapshotJson());
        List<FindingView> list = new ArrayList<>();
        for (JsonNode f : parse(r.outputJson()).get("findings")) {
            List<String> refs = new ArrayList<>();
            f.get("evidenceRefs").forEach(x -> refs.add(x.asText()));
            String type = f.get("type").asText();
            list.add(new FindingView(type, f.get("priority").asText(), refs, facts.render(snap, type, refs),
                    f.hasNonNull("note") ? f.get("note").asText() : null));
        }
        list.sort(Comparator.comparingInt(f -> Rules.PRIORITIES.indexOf(f.priority())));
        return list;
    }

    List<CheckView> checks(Row r) {
        List<CheckView> list = new ArrayList<>();
        for (JsonNode c : parse(r.outputJson()).get("recommendedChecks")) {
            List<String> refs = new ArrayList<>();
            if (c.has("refs")) {
                c.get("refs").forEach(x -> refs.add(x.asText()));
            }
            list.add(new CheckView(c.get("code").asText(), refs, c.hasNonNull("note") ? c.get("note").asText() : null,
                    FactRenderer.checkText(c.get("code").asText())));
        }
        return list;
    }

    List<LimitationView> limitations(Row r) {
        List<LimitationView> list = new ArrayList<>();
        for (JsonNode l : parse(r.outputJson()).get("limitations")) {
            list.add(new LimitationView(l.asText(), FactRenderer.limitationText(l.asText())));
        }
        return list;
    }

    static JsonNode parse(String s) {
        try {
            return s == null ? null : MAPPER.readTree(s);
        } catch (java.io.IOException e) {
            return null;
        }
    }
}
