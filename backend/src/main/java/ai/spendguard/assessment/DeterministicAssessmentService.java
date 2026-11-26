package ai.spendguard.assessment;

import ai.spendguard.assessment.persistence.DuplicateCheckRepository;
import ai.spendguard.assessment.persistence.DuplicateCheckRepository.Match;
import ai.spendguard.assessment.persistence.DuplicateCheckRepository.MatchKey;
import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.policy.PolicyEvaluator;
import ai.spendguard.policy.PolicyEvaluator.Context;
import ai.spendguard.policy.PolicyEvaluator.Result;
import ai.spendguard.policy.PolicyEvaluator.RuleResult;
import ai.spendguard.policy.PolicyVersionResolver;
import ai.spendguard.shared.fault.FaultInjector;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Policy and duplicate assessment of a freshly frozen revision (Doc/06). Runs inside the caller's submit transaction
 * (MANDATORY): an internal failure rolls the whole submission back, so every submitted revision has both assessments.
 */
@Service
public class DeterministicAssessmentService {

    public record Assessed(UUID policyAssessmentId, UUID duplicateAssessmentId) {}

    private static final int MAX_STORED_MATCHES = 20;

    private final JdbcClient jdbc;
    private final PolicyVersionResolver resolver;
    private final DuplicateCheckRepository duplicates;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final ObjectMapper json;
    private final FaultInjector faults;

    public DeterministicAssessmentService(JdbcClient jdbc, PolicyVersionResolver resolver, DuplicateCheckRepository duplicates,
                                          AuditService audit, IdGenerator ids, Clock clock, ObjectMapper json, FaultInjector faults) {
        this.jdbc = jdbc;
        this.resolver = resolver;
        this.duplicates = duplicates;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.json = json;
        this.faults = faults;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Assessed assessOnSubmit(RevisionSnapshot s, UUID actorUserId) {
        LocalDateTime now = Wire.utc(clock);
        UUID policyId = assessPolicy(s, now);
        UUID dupId = assessDuplicates(s, now);
        faults.hit(FaultInjector.AFTER_ASSESSMENT_INSERT);
        return new Assessed(policyId, dupId);
    }

    private UUID assessPolicy(RevisionSnapshot s, LocalDateTime now) {
        Context ctx = new Context(s.tenantId(), s.transactionDate(), s.tenantTimeZone(), s.category(), s.country(), s.employeeRole(),
                orgChain(s.tenantId(), s.orgUnitId()), s.amount(), s.currency());
        Result r = PolicyEvaluator.evaluate(ctx, resolver.resolve(s.tenantId(), s.transactionDate()));
        UUID id = ids.newId();
        jdbc.sql("""
                        INSERT INTO policy_assessment (id, tenant_id, expense_id, revision_id, revision_no, overall_result, incomplete, reasons_json,
                            context_json, input_hash, result_hash, engine_version, evaluated_at)
                        VALUES (:id, :t, :e, :r, :no, :overall, :inc, :reasons, :ctx, :ih, :rh, :ev, :now)
                        """).param("id", id).param("t", s.tenantId()).param("e", s.expenseId()).param("r", s.revisionId())
                .param("no", s.revisionNo()).param("overall", r.overall()).param("inc", r.incomplete()).param("reasons", write(r.reasons()))
                .param("ctx", r.contextJson()).param("ih", r.inputHash()).param("rh", r.resultHash())
                .param("ev", PolicyEvaluator.ENGINE_VERSION).param("now", now).update();
        r.versions().forEach(v -> jdbc.sql("""
                        INSERT INTO policy_assessment_policy_version (tenant_id, assessment_id, policy_id, policy_version_id)
                        VALUES (:t, :a, :p, :v)""").param("t", s.tenantId()).param("a", id).param("p", v.policyId()).param("v", v.versionId()).update());
        for (RuleResult rr : r.ruleResults()) {
            jdbc.sql("""
                            INSERT INTO policy_assessment_rule_result (id, tenant_id, assessment_id, policy_version_id, rule_id, outcome,
                                evaluated_amount, expense_currency, limit_amount, limit_currency, excess_amount, rule_snapshot_json)
                            VALUES (:id, :t, :a, :v, :rule, :o, :ea, :ec, :la, :lc, :ex, :snap)
                            """).param("id", ids.newId()).param("t", s.tenantId()).param("a", id).param("v", rr.policyVersionId())
                    .param("rule", rr.rule().id()).param("o", rr.outcome()).param("ea", rr.evaluatedAmount()).param("ec", rr.expenseCurrency())
                    .param("la", rr.limitAmount()).param("lc", rr.limitCurrency()).param("ex", rr.excessAmount())
                    .param("snap", PolicyEvaluator.ruleSnapshotJson(rr.rule())).update();
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("overall", r.overall());
        after.put("incomplete", r.incomplete());
        after.put("reasons", r.reasons());
        after.put("policyVersionIds", r.versions().stream().map(v -> v.versionId().toString()).toList());
        after.put("violatedRuleIds", r.ruleResults().stream().filter(x -> x.outcome().equals("EXCEEDS_LIMIT")).map(x -> x.rule().id().toString()).toList());
        after.put("resultHash", r.resultHash());
        audit.record(AuditEntry.system(s.tenantId(), "POLICY_ASSESSMENT", id, "POLICY_ASSESSED").expense(s.expenseId(), s.revisionNo()).after(after));
        return id;
    }

    private UUID assessDuplicates(RevisionSnapshot s, LocalDateTime now) {
        MatchKey key = new MatchKey(s.tenantId(), s.employeeMembershipId(), s.merchantNormalized(), s.category(), s.transactionDate(),
                s.currency(), s.amount());
        String hash = key.hash();
        if (!duplicates.lockKey(hash)) {
            throw new ApiException(ErrorCode.DUPLICATE_CHECK_BUSY, "The duplicate check is busy; retry shortly.").retryAfter(1);
        }
        List<Match> matches = duplicates.findExactMatches(key, s.expenseId());
        // TOP (21) in the query: more than 20 matches are reported as 21 ("at least"), the stored rows are capped at 20
        UUID id = ids.newId();
        String status = matches.isEmpty() ? "NO_MATCH" : "POSSIBLE_DUPLICATE";
        jdbc.sql("""
                        INSERT INTO duplicate_assessment (id, tenant_id, expense_id, revision_id, status, match_count, normalization_version,
                            match_key_hash, evaluated_at)
                        VALUES (:id, :t, :e, :r, :st, :c, :nv, :h, :now)
                        """).param("id", id).param("t", s.tenantId()).param("e", s.expenseId()).param("r", s.revisionId()).param("st", status)
                .param("c", matches.size()).param("nv", MerchantNormalizer.VERSION).param("h", hash).param("now", now).update();
        matches.stream().limit(MAX_STORED_MATCHES).forEach(m -> jdbc.sql("""
                        INSERT INTO duplicate_match (id, tenant_id, assessment_id, expense_id, matched_expense_id, matched_revision_id, match_type)
                        VALUES (:id, :t, :a, :e, :me, :mr, 'EXACT_BASELINE')
                        """).param("id", ids.newId()).param("t", s.tenantId()).param("a", id).param("e", s.expenseId())
                .param("me", m.expenseId()).param("mr", m.revisionId()).update());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", status);
        after.put("matchCount", matches.size());
        after.put("matchedExpenseIds", matches.stream().limit(MAX_STORED_MATCHES).map(m -> m.expenseId().toString()).toList());
        audit.record(AuditEntry.system(s.tenantId(), "DUPLICATE_ASSESSMENT", id, "DUPLICATE_ASSESSED").expense(s.expenseId(), s.revisionNo()).after(after));
        return id;
    }

    /** Ancestor chain [unit, parent, ..., root] of the owner's org unit; empty when the owner has none (Doc/06 section 2). */
    private List<UUID> orgChain(UUID tenantId, UUID orgUnitId) {
        if (orgUnitId == null) {
            return List.of();
        }
        return jdbc.sql("""
                        WITH chain AS (
                            SELECT id, parent_id, 0 AS lvl FROM org_unit WHERE tenant_id = :t AND id = :u
                            UNION ALL
                            SELECT o.id, o.parent_id, c.lvl + 1 FROM org_unit o JOIN chain c ON o.id = c.parent_id WHERE o.tenant_id = :t)
                        SELECT id FROM chain ORDER BY lvl
                        """).param("t", tenantId).param("u", orgUnitId).query((rs, i) -> UUID.fromString(rs.getString(1))).list();
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
