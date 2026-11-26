package ai.spendguard.policy;

import ai.spendguard.policy.PolicyEvaluator.RuleSnapshot;
import ai.spendguard.policy.PolicyEvaluator.VersionSnapshot;
import ai.spendguard.shared.db.Rows;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Doc/06 section 3: every policy contributes at most one version, the PUBLISHED one with the greatest effective_from that is
 * not after the transaction date. Both are tenant-local calendar dates compared as plain dates; drafts never take part.
 */
@Component
public class PolicyVersionResolver {

    public record Header(UUID policyId, UUID versionId, int versionNo, LocalDate effectiveFrom) {}

    private final JdbcClient jdbc;

    public PolicyVersionResolver(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Pure selection (unit-tested): latest effective_from not after the date, per policy. */
    public static List<Header> pick(Collection<Header> published, LocalDate txDate) {
        return published.stream().filter(h -> !h.effectiveFrom().isAfter(txDate))
                .collect(Collectors.groupingBy(Header::policyId, Collectors.maxBy(Comparator.comparing(Header::effectiveFrom))))
                .values().stream().flatMap(java.util.Optional::stream).toList();
    }

    public List<VersionSnapshot> resolve(UUID tenantId, LocalDate txDate) {
        List<Header> published = jdbc.sql("""
                        SELECT policy_id, id, version_no, effective_from FROM policy_version
                        WHERE tenant_id = :t AND status = 'PUBLISHED' AND effective_from <= :d
                        """).param("t", tenantId).param("d", txDate)
                .query((rs, i) -> new Header(Rows.uuid(rs, "policy_id"), Rows.uuid(rs, "id"), rs.getInt("version_no"),
                        rs.getObject("effective_from", LocalDate.class))).list();
        List<Header> chosen = pick(published, txDate);
        if (chosen.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<RuleSnapshot>> rules = jdbc.sql("""
                        SELECT policy_version_id, id, sort_order, name, category_code, country_code, employee_role_code, org_unit_id,
                               limit_amount, limit_currency
                        FROM policy_rule WHERE tenant_id = :t AND policy_version_id IN (:ids)
                        """).param("t", tenantId).param("ids", chosen.stream().map(Header::versionId).toList())
                .query((rs, i) -> Map.entry(Rows.uuid(rs, "policy_version_id"), new RuleSnapshot(Rows.uuid(rs, "id"), rs.getInt("sort_order"),
                        rs.getString("name"), rs.getString("category_code"), trim(rs.getString("country_code")),
                        rs.getString("employee_role_code"), Rows.uuid(rs, "org_unit_id"), rs.getBigDecimal("limit_amount"),
                        rs.getString("limit_currency").trim())))
                .list().stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        List<VersionSnapshot> out = new ArrayList<>();
        for (Header h : chosen) {
            out.add(new VersionSnapshot(h.policyId(), h.versionId(), h.versionNo(), h.effectiveFrom(), rules.getOrDefault(h.versionId(), List.of())));
        }
        return out;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }
}
