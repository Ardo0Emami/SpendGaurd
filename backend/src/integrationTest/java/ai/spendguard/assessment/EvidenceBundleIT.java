package ai.spendguard.assessment;

import static org.assertj.core.api.Assertions.assertThat;

import ai.spendguard.assessment.ml.EvidenceBundleBuilder.Built;
import ai.spendguard.shared.security.AppRole;
import ai.spendguard.support.TestFixtures.TenantFx;
import ai.spendguard.support.TestFixtures.UserFx;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Point-in-time and tenant isolation of the evidence-v1 bundle (08 3.2/3.4, AC-08.7), real SQL. */
class EvidenceBundleIT extends MlIntegrationTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final LocalDate TD = LocalDate.of(2026, 10, 13);

    private static LocalDateTime at(int month, int day, int h) {
        return LocalDateTime.of(2026, month, day, h, 0, 0);
    }

    private JsonNode bundle(TenantFx t, Exp e, UUID revisionId) throws Exception {
        Built b = bundleBuilder.build(t.id(), revisionId).orElseThrow();
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b.json().getBytes(StandardCharsets.UTF_8)))).isEqualTo(b.hash());
        return M.readTree(b.json());
    }

    private List<String> texts(JsonNode arr, String field) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(field == null ? n.asText() : n.get(field).asText()));
        return out;
    }

    @Test
    void pointInTimeAndTenantIsolation() throws Exception {
        TenantFx a = fx.tenant();
        UserFx x = fx.member(a, AppRole.EMPLOYEE);
        UserFx y = fx.member(a, AppRole.EMPLOYEE);
        jdbc.sql("INSERT INTO expense_category (tenant_id, code, display_name, sort_order) VALUES (:t, 'MEALS', N'Meals', 2)").param("t", a.id()).update();
        TenantFx b = fx.tenant();
        UserFx bx = fx.member(b, AppRole.EMPLOYEE);

        // the scored expense E: revision 1 (earlier), revision 2 (scored), submitted_at has milliseconds
        Exp e = expense(a, x.membershipId(), "aurora hotel", "777.00", TD, at(10, 10, 9));
        UUID rev2 = insertRevision(a, e.expenseId(), fx.id(), x.membershipId(), 2, "HOTEL", "aurora hotel", "680.00", TD, LocalDateTime.of(2026, 10, 14, 15, 3, 22, 500_000_000));
        jdbc.sql("UPDATE expense SET current_revision_no = 2, last_submitted_revision_no = 2 WHERE id = :id").param("id", e.expenseId()).update();

        expense(a, x.membershipId(), "aurora hotel", "100.00", LocalDate.of(2026, 10, 1), at(10, 2, 10));                  // included everywhere
        expense(a, y.membershipId(), "other place", "150.00", LocalDate.of(2026, 10, 5), at(10, 6, 10));                   // peer + stats only
        expense(a, x.membershipId(), "MEALS", "cafe", "40.00", LocalDate.of(2026, 10, 7), at(10, 8, 10));                  // employee + stats, not peer
        expense(a, x.membershipId(), "aurora hotel", "1.00", TD, LocalDateTime.of(2026, 10, 14, 15, 3, 22, 900_000_000));   // same second as asOf: excluded
        expense(a, x.membershipId(), "aurora hotel", "2.00", TD, at(10, 15, 9));                                           // later: excluded
        expense(a, x.membershipId(), "aurora hotel", "3.00", LocalDate.of(2026, 10, 20), at(10, 12, 9));                   // later transaction date: excluded
        expense(a, y.membershipId(), "aurora hotel", "80.00", LocalDate.of(2026, 3, 1), at(3, 2, 9));     // peer window only (>180 d)
        expense(a, y.membershipId(), "aurora hotel", "5.00", LocalDate.of(2025, 9, 1), LocalDateTime.of(2025, 9, 2, 9, 0)); // older than 365 d
        // superseded revisions of another expense: only the latest one submitted before asOf counts
        Exp s = expense(a, y.membershipId(), "aurora hotel", "111.00", LocalDate.of(2026, 10, 2), at(10, 3, 9));
        insertRevision(a, s.expenseId(), fx.id(), y.membershipId(), 2, "HOTEL", "aurora hotel", "222.00", LocalDate.of(2026, 10, 2), at(10, 4, 9));
        insertRevision(a, s.expenseId(), fx.id(), y.membershipId(), 3, "HOTEL", "aurora hotel", "333.00", LocalDate.of(2026, 10, 2), at(10, 20, 9));
        // draft: never submitted
        UUID draftExpense = fx.id();
        jdbc.sql("INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no) VALUES (:id, :t, :m, 'DRAFT', 1)")
                .param("id", draftExpense).param("t", a.id()).param("m", x.membershipId()).update();
        jdbc.sql("INSERT INTO expense_revision (id, tenant_id, expense_id, employee_membership_id, revision_no, category_code, amount) VALUES (:id, :t, :e, :m, 1, 'HOTEL', 9.99)")
                .param("id", fx.id()).param("t", a.id()).param("e", draftExpense).param("m", x.membershipId()).update();
        // another tenant: identical shape, distinctive amounts (AC-08.7)
        expense(b, bx.membershipId(), "aurora hotel", "999.99", LocalDate.of(2026, 10, 1), at(10, 2, 10));
        expense(b, bx.membershipId(), "aurora hotel", "888.88", LocalDate.of(2026, 10, 1), at(10, 3, 10));

        JsonNode j = bundle(a, e, rev2);
        assertThat(j.get("schema").asText()).isEqualTo("evidence-v1");
        assertThat(j.get("asOf").asText()).isEqualTo("2026-10-14T15:03:22Z");
        assertThat(j.get("expense").get("amount").asText()).isEqualTo("680.00");
        assertThat(j.get("expense").get("merchantNormalized").asText()).isEqualTo("aurora hotel");

        JsonNode emp = j.get("employeeHistory");
        assertThat(emp.get("truncated").asBoolean()).isFalse();
        assertThat(texts(emp.get("rows"), "amount")).containsExactly("100.00", "40.00"); // ascending by submittedAt
        assertThat(texts(emp.get("rows"), "submittedAt")).containsExactly("2026-10-02T10:00:00Z", "2026-10-08T10:00:00Z");

        JsonNode peers = j.get("peerSample");
        assertThat(peers.get("category").asText()).isEqualTo("HOTEL");
        assertThat(texts(peers.get("amounts"), null)).containsExactlyInAnyOrder("100.00", "150.00", "80.00", "222.00");

        JsonNode stats = j.get("tenantMerchantStats");
        assertThat(stats.get("totalCount").asInt()).isEqualTo(4); // 100, 150, 40, 222 (the 2026-03-02 row is outside the 180 d window)
        assertThat(stats.get("merchantCount").asInt()).isEqualTo(2); // "aurora hotel": 100.00 and 222.00
        assertThat(M.writeValueAsString(j)).doesNotContain(a.id().toString()).doesNotContain("999.99").doesNotContain("888.88")
                .doesNotContain("9.99").doesNotContain("777.00").doesNotContain("\"1.00\"").doesNotContain("\"2.00\"").doesNotContain("\"3.00\"")
                .doesNotContain("\"111.00\"").doesNotContain("\"333.00\"").doesNotContain("\"5.00\"");
    }

    @Test
    void tenantWindowAndCapsAndCanonicalForm() throws Exception {
        TenantFx a = fx.tenant();
        UserFx x = fx.member(a, AppRole.EMPLOYEE);
        Exp e = expense(a, x.membershipId(), "aurora hotel", "680.00", TD, LocalDateTime.of(2026, 10, 14, 15, 3, 22));
        // 301 employee rows, oldest 2026-07-01 ... : the cap keeps the 300 most recent
        for (int i = 0; i < 301; i++) {
            expense(a, x.membershipId(), "m" + (i % 3), "10." + String.format("%02d", i % 100), TD.minusDays(30), LocalDateTime.of(2026, 7, 1, 0, 0).plusHours(i));
        }
        JsonNode j = bundle(a, e, e.revisionId());
        JsonNode emp = j.get("employeeHistory");
        assertThat(emp.get("truncated").asBoolean()).isTrue();
        assertThat(emp.get("rows")).hasSize(300);
        assertThat(emp.get("rows").get(0).get("submittedAt").asText()).isEqualTo("2026-07-01T01:00:00Z"); // the oldest row (hour 0) was dropped
        assertThat(emp.get("rows").get(299).get("submittedAt").asText()).isEqualTo("2026-07-13T12:00:00Z");
        assertThat(j.get("peerSample").get("truncated").asBoolean()).isFalse();
        assertThat(j.get("peerSample").get("amounts")).hasSize(301);
        assertThat(j.get("tenantMerchantStats").get("totalCount").asInt()).isEqualTo(301);
        assertThat(bundleBuilder.build(a.id(), e.revisionId()).orElseThrow().json()).startsWith("{\"asOf\":\"2026-10-14T15:03:22Z\",\"employeeHistory\":{\"cap\":300");
        // deterministic: the same inputs give the same bytes and hash
        assertThat(bundleBuilder.build(a.id(), e.revisionId()).orElseThrow()).isEqualTo(bundleBuilder.build(a.id(), e.revisionId()).orElseThrow());
        // a foreign tenant id never resolves the revision
        assertThat(bundleBuilder.build(fx.tenant().id(), e.revisionId())).isEmpty();
    }
}
