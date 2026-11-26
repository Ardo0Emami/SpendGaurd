package ai.spendguard.policy;

import ai.spendguard.shared.crypto.Sha256;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The deterministic policy engine (Doc/06 sections 4-9): a pure function of the evaluation context and the loaded policy
 * version snapshots. No clock, no database, no randomness, no ML input; exact BigDecimal arithmetic, no currency conversion.
 */
public final class PolicyEvaluator {

    public static final String ENGINE_VERSION = "1";

    private static final ObjectMapper CANONICAL = new ObjectMapper();

    private PolicyEvaluator() {}

    public record RuleSnapshot(UUID id, int sortOrder, String name, String category, String country, String employeeRole,
                               UUID orgUnitId, BigDecimal limitAmount, String limitCurrency) {}

    public record VersionSnapshot(UUID policyId, UUID versionId, int versionNo, LocalDate effectiveFrom, List<RuleSnapshot> rules) {}

    public record Context(UUID tenantId, LocalDate transactionDate, String tenantTimeZone, String category, String country,
                          String employeeRole, List<UUID> orgUnitChain, BigDecimal amount, String currency) {}

    public record RuleResult(RuleSnapshot rule, UUID policyVersionId, String outcome, BigDecimal evaluatedAmount, String expenseCurrency,
                             BigDecimal limitAmount, String limitCurrency, BigDecimal excessAmount) {}

    public record Result(String overall, boolean incomplete, List<String> reasons, List<VersionSnapshot> versions,
                         List<RuleResult> ruleResults, String inputHash, String resultHash, String contextJson) {}

    public static Result evaluate(Context ctx, List<VersionSnapshot> chosen) {
        List<VersionSnapshot> versions = chosen.stream().sorted(Comparator.comparing(v -> v.policyId().toString())).toList();
        BigDecimal amount = ctx.amount().setScale(4);
        List<RuleResult> results = new ArrayList<>();
        for (VersionSnapshot v : versions) {
            v.rules().stream().sorted(Comparator.comparingInt(RuleSnapshot::sortOrder).thenComparing(r -> r.id().toString()))
                    .filter(r -> applies(r, ctx)).forEach(r -> results.add(limit(r, v.versionId(), amount, ctx.currency())));
        }
        long exceeds = results.stream().filter(r -> r.outcome().equals("EXCEEDS_LIMIT")).count();
        long mismatch = results.stream().filter(r -> r.outcome().equals("CURRENCY_MISMATCH")).count();
        String overall;
        boolean incomplete;
        List<String> reasons;
        if (versions.isEmpty()) {
            overall = "NOT_EVALUATED";
            incomplete = true;
            reasons = List.of("NO_APPLICABLE_POLICY");
        } else if (results.isEmpty()) {
            overall = "NOT_EVALUATED";
            incomplete = true;
            reasons = List.of("NO_MATCHING_RULE");
        } else if (exceeds > 0) {
            overall = "VIOLATION";
            incomplete = mismatch > 0;
            reasons = mismatch > 0 ? List.of("CURRENCY_MISMATCH") : List.of();
        } else if (mismatch > 0) {
            overall = "NOT_EVALUATED";
            incomplete = true;
            reasons = List.of("CURRENCY_MISMATCH");
        } else {
            overall = "COMPLIANT";
            incomplete = false;
            reasons = List.of();
        }
        String contextJson = contextJson(ctx, amount, versions);
        String inputHash = Sha256.hex(contextJson + "|" + versions.stream().flatMap(v -> v.rules().stream())
                .sorted(Comparator.comparing(r -> r.id().toString())).map(PolicyEvaluator::ruleSnapshotJson).toList());
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("overall", overall);
        res.put("incomplete", incomplete);
        res.put("reasons", reasons);
        res.put("rules", results.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ruleId", r.rule().id().toString());
            m.put("outcome", r.outcome());
            m.put("excess", r.excessAmount() == null ? null : r.excessAmount().toPlainString());
            return m;
        }).toList());
        return new Result(overall, incomplete, reasons, versions, results, inputHash, Sha256.hex(write(res)), contextJson);
    }

    static boolean applies(RuleSnapshot r, Context c) {
        return (r.category() == null || r.category().equals(c.category()))
                && (r.country() == null || r.country().equals(c.country()))
                && (r.employeeRole() == null || r.employeeRole().equals(c.employeeRole()))
                && (r.orgUnitId() == null || c.orgUnitChain().contains(r.orgUnitId()));
    }

    private static RuleResult limit(RuleSnapshot r, UUID versionId, BigDecimal amount, String currency) {
        BigDecimal limit = r.limitAmount().setScale(4);
        if (!r.limitCurrency().equals(currency)) {
            return new RuleResult(r, versionId, "CURRENCY_MISMATCH", amount, currency, limit, r.limitCurrency(), null);
        }
        if (amount.compareTo(limit) > 0) {
            return new RuleResult(r, versionId, "EXCEEDS_LIMIT", amount, currency, limit, r.limitCurrency(), amount.subtract(limit));
        }
        return new RuleResult(r, versionId, "WITHIN_LIMIT", amount, currency, limit, r.limitCurrency(), null);
    }

    private static String contextJson(Context c, BigDecimal amount, List<VersionSnapshot> versions) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("engineVersion", ENGINE_VERSION);
        m.put("transactionDate", c.transactionDate().toString());
        m.put("tenantTimeZone", c.tenantTimeZone());
        m.put("category", c.category());
        m.put("country", c.country());
        m.put("employeeRole", c.employeeRole());
        m.put("orgUnitChain", c.orgUnitChain().stream().map(UUID::toString).toList());
        m.put("amount", amount.toPlainString());
        m.put("currency", c.currency());
        m.put("versions", versions.stream().map(v -> {
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("policyId", v.policyId().toString());
            vm.put("policyVersionId", v.versionId().toString());
            vm.put("versionNo", v.versionNo());
            vm.put("effectiveFrom", v.effectiveFrom().toString());
            return vm;
        }).toList());
        return write(m);
    }

    /** Complete rule definition as stored in {@code policy_assessment_rule_result.rule_snapshot_json}. */
    public static String ruleSnapshotJson(RuleSnapshot r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleId", r.id().toString());
        m.put("sortOrder", r.sortOrder());
        m.put("name", r.name());
        m.put("category", r.category());
        m.put("country", r.country());
        m.put("employeeRole", r.employeeRole());
        m.put("orgUnitId", r.orgUnitId() == null ? null : r.orgUnitId().toString());
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("amount", r.limitAmount().setScale(4).toPlainString());
        limit.put("currency", r.limitCurrency());
        m.put("limit", limit);
        return write(m);
    }

    private static String write(Object o) {
        try {
            return CANONICAL.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
