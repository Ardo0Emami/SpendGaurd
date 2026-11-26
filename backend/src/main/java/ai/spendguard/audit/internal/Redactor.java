package ai.spendguard.audit.internal;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Allow-list redaction of audit payloads (05 section 13, 07 section 9.1). Per resource type only the listed keys survive;
 * unknown resource types keep nothing. Passwords, tokens, session ids and free text are therefore impossible to persist by
 * construction. Later modules extend {@link #ALLOWED} when they add resource types.
 */
@Component
public class Redactor {

    private static final Set<String> NONE = Set.of();

    static final Map<String, Set<String>> ALLOWED = Map.ofEntries(
            Map.entry("TENANT", Set.of("slug", "displayName", "status", "defaultCurrency", "timeZone", "reason", "permission")),
            Map.entry("MEMBERSHIP", Set.of("userId", "emailHash", "orgUnitId", "employeeRole", "roles", "status", "reason", "permission")),
            Map.entry("INVITATION", Set.of("membershipId", "expiresAt", "reason", "mode", "failureCount", "priorInvalidated", "locked")),
            Map.entry("ORG_UNIT", Set.of("name", "parentId", "active")),
            Map.entry("EMPLOYEE_ROLE", Set.of("codes")),
            Map.entry("CATEGORY", Set.of("code", "displayName", "active")),
            Map.entry("POLICY", Set.of("name", "version")),
            Map.entry("POLICY_VERSION", Set.of("status", "effectiveFrom", "ruleCount", "rulesHash", "versionNo", "errorCodes")),
            Map.entry("USER_ACCOUNT", Set.of("emailHash", "maskedEmail", "reason", "mode", "isPlatformAdmin", "count", "retryAfterSeconds",
                    "permission")),
            Map.entry("AUTH", Set.of("emailHash", "reason")),
            Map.entry("MODEL_VERSION", Set.of("version", "status", "sha256", "threshold", "featureSchemaVersion", "fromVersion", "toVersion")),
            Map.entry("ML_ASSESSMENT", Set.of("status", "errorCode", "riskLevel", "modelVersion", "generation", "attemptNo",
                    "previousAssessmentId", "supersededAssessmentId")),
            Map.entry("EXPLANATION", Set.of("status", "provider", "modelId", "promptVersion", "templateVersion", "snapshotHash", "reasons",
                    "reason", "inputTokens", "outputTokens")),
            Map.entry("EXPENSE", Set.of("status", "amount", "currency", "category", "revisionNo", "merchant", "transactionDate",
                    "descriptionSha256", "descriptionLength", "changedFields", "materialChange", "decision", "reason",
                    "requiredAcknowledgements", "acknowledgedSignals", "idempotencyKeyHash", "permission", "observedEvidence", "evidenceToken",
                    "assessments", "assessmentId", "type", "riskLevel", "viewedExplanationId", "expectedVersion", "currentVersion",
                    "currentEvidenceToken", "attemptedDecision", "denialReason", "missingAcknowledgements", "fromStatus", "toStatus")),
            Map.entry("POLICY_ASSESSMENT", Set.of("overall", "incomplete", "reasons", "policyVersionIds", "violatedRuleIds", "resultHash")),
            Map.entry("DUPLICATE_ASSESSMENT", Set.of("status", "matchCount", "matchedExpenseIds")),
            Map.entry("REVIEW_FEEDBACK", Set.of("signal", "usefulness", "modelVersion", "assessmentId")));

    public Map<String, Object> redact(String resourceType, Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return Map.of();
        }
        Set<String> allowed = ALLOWED.getOrDefault(resourceType, NONE);
        Map<String, Object> out = new LinkedHashMap<>();
        payload.forEach((k, v) -> {
            if (allowed.contains(k) && v != null) {
                out.put(k, clean(v, allowed));
            }
        });
        return out;
    }

    private static Object clean(Object v, Set<String> allowed) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> nested = new LinkedHashMap<>();
            m.forEach((k, x) -> {
                if (allowed.contains(String.valueOf(k)) && x != null) {
                    nested.put(String.valueOf(k), clean(x, allowed));
                }
            });
            return nested;
        }
        if (v instanceof List<?> l) {
            return l.stream().map(x -> clean(x, allowed)).toList();
        }
        return v;
    }
}
