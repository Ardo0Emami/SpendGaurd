package ai.spendguard.policy;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.policy.PolicyEvaluator.Context;
import ai.spendguard.policy.PolicyEvaluator.Result;
import ai.spendguard.policy.PolicyEvaluator.RuleSnapshot;
import ai.spendguard.policy.PolicyEvaluator.VersionSnapshot;
import ai.spendguard.policy.PolicyVersionResolver.Header;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** AC-03.1-03.5, 03.7: Doc/06 sections 3-6 and 9 (table-driven and property checks of the pure engine). */
class PolicyEvaluatorTest {

    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID POLICY = UUID.randomUUID();
    private static final UUID UNIT_SALES = UUID.randomUUID();
    private static final UUID UNIT_EAST = UUID.randomUUID();

    private static RuleSnapshot rule(String category, String country, String role, UUID unit, String limit, String ccy) {
        return new RuleSnapshot(UUID.randomUUID(), 1, null, category, country, role, unit, new BigDecimal(limit), ccy);
    }

    private static VersionSnapshot version(RuleSnapshot... rules) {
        return new VersionSnapshot(POLICY, UUID.randomUUID(), 1, LocalDate.of(2026, 1, 1), List.of(rules));
    }

    private static Context ctx(String category, String amount, String ccy, String country, String role, List<UUID> chain) {
        return new Context(TENANT, LocalDate.of(2026, 11, 20), "America/Toronto", category, country, role, chain, new BigDecimal(amount), ccy);
    }

    private static Result hotel(String amount, String ccy) {
        return PolicyEvaluator.evaluate(ctx("HOTEL", amount, ccy, "CA", "STAFF", List.of()), List.of(version(rule("HOTEL", null, null, null, "350.00", "CAD"))));
    }

    @Test
    void boundaryEqualIsWithinAndOneCentOverIsAViolation() {
        assertThat(hotel("350.00", "CAD").overall()).isEqualTo("COMPLIANT");
        assertThat(hotel("350", "CAD").overall()).isEqualTo("COMPLIANT"); // scale-insensitive
        Result over = hotel("350.01", "CAD");
        assertThat(over.overall()).isEqualTo("VIOLATION");
        assertThat(over.ruleResults().get(0).excessAmount()).isEqualByComparingTo("0.01");
        assertThat(hotel("680.00", "CAD").ruleResults().get(0).excessAmount()).isEqualByComparingTo("330.00");
        assertThat(hotel("120.00", "CAD").incomplete()).isFalse();
    }

    @Test
    void noVersionAndNoRuleAreNotEvaluatedWithAReason() {
        Result none = PolicyEvaluator.evaluate(ctx("HOTEL", "10", "CAD", "CA", "STAFF", List.of()), List.of());
        assertThat(none.overall()).isEqualTo("NOT_EVALUATED");
        assertThat(none.incomplete()).isTrue();
        assertThat(none.reasons()).containsExactly("NO_APPLICABLE_POLICY");
        Result noRule = PolicyEvaluator.evaluate(ctx("AIRFARE", "500", "CAD", "CA", "STAFF", List.of()),
                List.of(version(rule("HOTEL", null, null, null, "350", "CAD"))));
        assertThat(noRule.reasons()).containsExactly("NO_MATCHING_RULE");
    }

    @Test
    void currencyMismatchIsRecordedNeverConverted() {
        Result r = hotel("300.00", "USD");
        assertThat(r.overall()).isEqualTo("NOT_EVALUATED");
        assertThat(r.reasons()).containsExactly("CURRENCY_MISMATCH");
        assertThat(r.ruleResults().get(0).outcome()).isEqualTo("CURRENCY_MISMATCH");
        // known violation + unevaluable limit: VIOLATION with incomplete = true
        Result mixed = PolicyEvaluator.evaluate(ctx("HOTEL", "300", "USD", "CA", "STAFF", List.of()), List.of(version(
                rule("HOTEL", null, null, null, "350", "CAD"), rule("HOTEL", "CA", null, null, "250", "USD"))));
        assertThat(mixed.overall()).isEqualTo("VIOLATION");
        assertThat(mixed.incomplete()).isTrue();
        assertThat(mixed.reasons()).containsExactly("CURRENCY_MISMATCH");
    }

    @Test
    void overlappingRulesAllAppearAndTheStrictestDecides() {
        Result r = PolicyEvaluator.evaluate(ctx("HOTEL", "320.00", "CAD", "CA", "STAFF", List.of(UNIT_EAST, UNIT_SALES)), List.of(version(
                rule("HOTEL", null, null, null, "350", "CAD"), rule("HOTEL", "CA", "STAFF", null, "300", "CAD"),
                rule("HOTEL", null, null, UNIT_SALES, "330", "CAD"), rule("HOTEL", "DE", null, null, "100", "CAD"),
                rule("HOTEL", null, "MANAGER", null, "100", "CAD"))));
        assertThat(r.ruleResults()).hasSize(3);
        assertThat(r.overall()).isEqualTo("VIOLATION");
        assertThat(r.ruleResults()).extracting(x -> x.outcome()).containsExactlyInAnyOrder("WITHIN_LIMIT", "EXCEEDS_LIMIT", "WITHIN_LIMIT");
    }

    @Test
    void unitScopeCoversDescendantsButNotOtherUnitsOrUnitlessOwners() {
        VersionSnapshot v = version(rule(null, null, null, UNIT_SALES, "10", "CAD"));
        assertThat(PolicyEvaluator.evaluate(ctx("HOTEL", "50", "CAD", "CA", "STAFF", List.of(UNIT_EAST, UNIT_SALES)), List.of(v)).overall()).isEqualTo("VIOLATION");
        assertThat(PolicyEvaluator.evaluate(ctx("HOTEL", "50", "CAD", "CA", "STAFF", List.of(UUID.randomUUID())), List.of(v)).reasons()).containsExactly("NO_MATCHING_RULE");
        assertThat(PolicyEvaluator.evaluate(ctx("HOTEL", "50", "CAD", "CA", "STAFF", List.of()), List.of(v)).reasons()).containsExactly("NO_MATCHING_RULE");
    }

    @Test
    void identicalInputReproducesBothHashesRegardlessOfRuleListOrder() {
        List<RuleSnapshot> rules = new ArrayList<>(List.of(rule("HOTEL", null, null, null, "350", "CAD"), rule("HOTEL", "CA", null, null, "300", "CAD")));
        VersionSnapshot v = new VersionSnapshot(POLICY, UUID.randomUUID(), 2, LocalDate.of(2026, 1, 1), rules);
        Context c = ctx("HOTEL", "320.00", "CAD", "CA", "STAFF", List.of());
        Result a = PolicyEvaluator.evaluate(c, List.of(v));
        Collections.reverse(rules);
        Result b = PolicyEvaluator.evaluate(c, List.of(new VersionSnapshot(POLICY, v.versionId(), 2, v.effectiveFrom(), List.copyOf(rules))));
        assertThat(b.inputHash()).isEqualTo(a.inputHash());
        assertThat(b.resultHash()).isEqualTo(a.resultHash());
        assertThat(a.contextJson()).contains("\"amount\":\"320.0000\"");
    }

    @Test
    void versionSelectionUsesTheGreatestEffectiveDateNotAfterTheTransactionDate() {
        UUID other = UUID.randomUUID();
        Header v1 = new Header(POLICY, UUID.randomUUID(), 1, LocalDate.of(2026, 1, 1));
        Header v2 = new Header(POLICY, UUID.randomUUID(), 2, LocalDate.of(2026, 12, 1));
        Header o1 = new Header(other, UUID.randomUUID(), 1, LocalDate.of(2026, 6, 1));
        assertThat(PolicyVersionResolver.pick(List.of(v1, v2), LocalDate.of(2026, 11, 30))).containsExactly(v1);
        assertThat(PolicyVersionResolver.pick(List.of(v1, v2), LocalDate.of(2026, 12, 1))).containsExactly(v2); // inclusive boundary
        assertThat(PolicyVersionResolver.pick(List.of(v1, v2), LocalDate.of(2025, 12, 31))).isEmpty();
        assertThat(PolicyVersionResolver.pick(List.of(v1, v2, o1), LocalDate.of(2026, 7, 1))).containsExactlyInAnyOrder(v1, o1);
    }
}
