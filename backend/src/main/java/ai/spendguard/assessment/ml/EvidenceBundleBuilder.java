package ai.spendguard.assessment.ml;

import ai.spendguard.shared.db.Rows;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Builds the tenant-blind {@code evidence-v1} bundle (08 section 3.4, 03 section 9) with tenant-scoped point-in-time SQL
 * over expense_revision. Point in time (08 3.2): only the latest revision submitted strictly before {@code asOf} of every OTHER
 * expense, same tenant, never drafts, never the scored expense or its revisions. {@code asOf} is {@code submitted_at}
 * truncated to whole seconds because the wire format and the service invariants have second resolution; the cutoff therefore
 * excludes rows submitted in the same second (shortcut: matches the Python selector, which works on integer seconds).
 */
@Component
public class EvidenceBundleBuilder {

    public static final int EMP_WINDOW_DAYS = 180;
    public static final int EMP_CAP = 300;
    public static final int PEER_WINDOW_DAYS = 365;
    public static final int PEER_CAP = 500;
    public static final int TENANT_WINDOW_DAYS = 180;

    /** {@code json} is the canonical bundle (what is sent and hashed); {@code hash} its SHA-256. */
    public record Built(String json, String hash) {}

    private record Revision(UUID expenseId, UUID membershipId, LocalDate transactionDate, String category, String merchant,
                            BigDecimal amount, String currency, String country, LocalDateTime submittedAt) {}

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    private static final String LATEST = """
            WITH latest AS (
              SELECT r.id, r.transaction_date, r.submitted_at, r.category_code, r.merchant_normalized, r.amount, r.currency,
                     ROW_NUMBER() OVER (PARTITION BY r.expense_id ORDER BY r.submitted_at DESC, r.revision_no DESC) AS rn
              FROM expense_revision r
              WHERE r.tenant_id = :t AND r.submitted_at IS NOT NULL AND r.submitted_at < :asOf
                AND r.submitted_at >= :lower AND r.expense_id <> :exp %s)
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper canonical;

    public EvidenceBundleBuilder(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.canonical = mapper.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public Optional<Built> build(UUID tenantId, UUID revisionId) {
        Optional<Revision> found = jdbc.sql("""
                        SELECT expense_id, employee_membership_id, transaction_date, category_code, merchant_normalized, amount,
                               currency, country, submitted_at
                        FROM expense_revision WHERE tenant_id = :t AND id = :id AND submitted_at IS NOT NULL
                        """)
                .param("t", tenantId).param("id", revisionId)
                .query((rs, n) -> new Revision(Rows.uuid(rs, "expense_id"), Rows.uuid(rs, "employee_membership_id"),
                        rs.getObject("transaction_date", LocalDate.class), rs.getString("category_code"),
                        rs.getString("merchant_normalized"), rs.getBigDecimal("amount"), rs.getString("currency"),
                        rs.getString("country"), Rows.ts(rs, "submitted_at")))
                .optional();
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Revision r = found.get();
        LocalDateTime asOf = r.submittedAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

        List<Map<String, Object>> emp = new ArrayList<>(jdbc.sql(LATEST.formatted("AND r.employee_membership_id = :emp") + """
                        SELECT TOP (:top) transaction_date, submitted_at, category_code, merchant_normalized, amount, currency
                        FROM latest WHERE rn = 1 AND transaction_date <= :td AND submitted_at >= :empLower
                        ORDER BY submitted_at DESC, id DESC
                        """)
                .param("t", tenantId).param("asOf", asOf).param("lower", asOf.minusDays(PEER_WINDOW_DAYS)).param("exp", r.expenseId())
                .param("emp", r.membershipId()).param("top", EMP_CAP + 1).param("td", r.transactionDate())
                .param("empLower", asOf.minusDays(EMP_WINDOW_DAYS))
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("transactionDate", rs.getObject("transaction_date", LocalDate.class).toString());
                    m.put("submittedAt", TS.format(Rows.ts(rs, "submitted_at").atOffset(ZoneOffset.UTC)));
                    m.put("category", rs.getString("category_code"));
                    m.put("merchantNormalized", rs.getString("merchant_normalized"));
                    m.put("amount", amount(rs.getBigDecimal("amount")));
                    m.put("currency", rs.getString("currency"));
                    return m;
                }).list());
        boolean empTruncated = emp.size() > EMP_CAP;
        if (empTruncated) {
            emp.remove(EMP_CAP); // newest first: the extra row is the oldest
        }
        Collections.reverse(emp); // emitted ascending

        List<String> peers = new ArrayList<>(jdbc.sql(LATEST.formatted("") + """
                        SELECT TOP (:top) amount FROM latest
                        WHERE rn = 1 AND transaction_date <= :td AND category_code = :cat AND currency = :cur
                        ORDER BY submitted_at DESC, id DESC
                        """)
                .param("t", tenantId).param("asOf", asOf).param("lower", asOf.minusDays(PEER_WINDOW_DAYS)).param("exp", r.expenseId())
                .param("top", PEER_CAP + 1).param("td", r.transactionDate()).param("cat", r.category()).param("cur", r.currency())
                .query((rs, n) -> amount(rs.getBigDecimal("amount"))).list());
        boolean peerTruncated = peers.size() > PEER_CAP;
        if (peerTruncated) {
            peers.remove(PEER_CAP);
        }

        long[] stats = jdbc.sql(LATEST.formatted("") + """
                        SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN merchant_normalized = :m THEN 1 ELSE 0 END), 0) AS mc
                        FROM latest WHERE rn = 1 AND transaction_date <= :td AND submitted_at >= :tenLower
                        """)
                .param("t", tenantId).param("asOf", asOf).param("lower", asOf.minusDays(PEER_WINDOW_DAYS)).param("exp", r.expenseId())
                .param("m", r.merchant()).param("td", r.transactionDate()).param("tenLower", asOf.minusDays(TENANT_WINDOW_DAYS))
                .query((rs, n) -> new long[]{rs.getLong("total"), rs.getLong("mc")}).single();

        Map<String, Object> expense = new LinkedHashMap<>();
        expense.put("transactionDate", r.transactionDate().toString());
        expense.put("category", r.category());
        expense.put("merchantNormalized", r.merchant());
        expense.put("amount", amount(r.amount()));
        expense.put("currency", r.currency());
        expense.put("country", r.country());
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("schema", "evidence-v1");
        bundle.put("featureSchema", "fs-v1");
        bundle.put("asOf", TS.format(asOf.atOffset(ZoneOffset.UTC)));
        bundle.put("expense", expense);
        bundle.put("employeeHistory", Map.of("windowDays", EMP_WINDOW_DAYS, "cap", EMP_CAP, "truncated", empTruncated, "rows", emp));
        bundle.put("peerSample", Map.of("category", r.category(), "currency", r.currency(), "windowDays", PEER_WINDOW_DAYS,
                "cap", PEER_CAP, "truncated", peerTruncated, "amounts", peers));
        bundle.put("tenantMerchantStats", Map.of("windowDays", TENANT_WINDOW_DAYS, "merchantCount", stats[1], "totalCount", stats[0]));
        try {
            String json = canonical.writeValueAsString(bundle); // sorted keys, no whitespace, UTF-8 (Python canonical_json)
            return Optional.of(new Built(json, HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8)))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("bundle serialization failed", e);
        }
    }

    /** DECIMAL(19,4) as the shortest string with at least two decimals ("680.00"), the wire form of 08 section 3.4. */
    static String amount(BigDecimal a) {
        BigDecimal s = a.stripTrailingZeros();
        return (s.scale() < 2 ? s.setScale(2) : s).toPlainString();
    }
}
