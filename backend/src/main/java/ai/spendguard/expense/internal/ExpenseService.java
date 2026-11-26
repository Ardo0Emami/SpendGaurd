package ai.spendguard.expense.internal;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.expense.ExpenseLookup;
import ai.spendguard.expense.ExpenseLookup.ExpenseHeader;
import ai.spendguard.expense.internal.ExpenseValidator.Input;
import ai.spendguard.expense.internal.RevisionRepo.Fields;
import ai.spendguard.expense.internal.RevisionRepo.Rev;
import ai.spendguard.shared.crypto.Sha256;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.fault.FaultInjector;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.money.CurrencyCatalog;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.PageResponse;
import ai.spendguard.shared.web.Params;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Draft lifecycle (T1, T2, T7) and the expense read models (Doc/10 section 3.5). */
@Service
class ExpenseService {

    private final JdbcClient jdbc;
    private final ExpenseLookup lookup;
    private final RevisionRepo revisions;
    private final ExpenseValidator validator;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final CurrencyCatalog currencies;
    private final FaultInjector faults;
    private final TransactionTemplate tx;

    ExpenseService(JdbcClient jdbc, ExpenseLookup lookup, RevisionRepo revisions, ExpenseValidator validator, AuditService audit,
                   IdGenerator ids, Clock clock, CurrencyCatalog currencies, FaultInjector faults, PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.lookup = lookup;
        this.revisions = revisions;
        this.validator = validator;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.currencies = currencies;
        this.faults = faults;
        this.tx = new TransactionTemplate(tm);
    }

    LocalDate today(TenantContext ctx) {
        return clock.instant().atZone(ctx.zone()).toLocalDate();
    }

    static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }

    /** The expense, only when the caller owns it (404 otherwise: employees never learn about foreign expenses). */
    ExpenseHeader owned(TenantContext ctx, UUID expenseId) {
        return lookup.find(ctx.tenantId(), expenseId).filter(h -> h.ownerMembershipId().equals(ctx.membershipId())).orElseThrow(ExpenseService::notFound);
    }

    /** Owner, or a REVIEWER/AUDITOR for a non-draft expense (HC4, HC6). */
    ExpenseHeader visible(TenantContext ctx, UUID expenseId) {
        ExpenseHeader h = lookup.find(ctx.tenantId(), expenseId).orElseThrow(ExpenseService::notFound);
        if (h.ownerMembershipId().equals(ctx.membershipId())) {
            return h;
        }
        if (ctx.has(Permission.EXPENSE_READ_ANY) && !h.status().equals("DRAFT")) {
            return h;
        }
        throw notFound();
    }

    // ----------------------------------------------------------------------------------------------------- commands

    Map<String, Object> create(TenantContext ctx, Input in) {
        Fields f = validator.forDraft(ctx.tenantId(), in, today(ctx));
        UUID expenseId = ids.newId();
        tx.executeWithoutResult(st -> {
            LocalDateTime now = Wire.utc(clock);
            jdbc.sql("""
                            INSERT INTO expense (id, tenant_id, employee_membership_id, status, current_revision_no, created_at, updated_at)
                            VALUES (:id, :t, :m, 'DRAFT', 1, :now, :now)
                            """).param("id", expenseId).param("t", ctx.tenantId()).param("m", ctx.membershipId()).param("now", now).update();
            revisions.insert(ids.newId(), ctx.tenantId(), expenseId, ctx.membershipId(), 1, f, now);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("status", "DRAFT");
            after.put("revisionNo", 1);
            after.put("changedFields", changed(null, f));
            audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPENSE", expenseId, "EXPENSE_CREATED").expense(expenseId, 1).after(after));
        });
        return detail(ctx, expenseId);
    }

    Map<String, Object> update(TenantContext ctx, UUID expenseId, Input in, String expectedVersion) {
        tx.executeWithoutResult(st -> {
            ExpenseHeader h = owned(ctx, expenseId);
            if (!h.version().equals(expectedVersion)) {
                throw stale(h.version());
            }
            if (!h.status().equals("DRAFT") && !h.status().equals("NEEDS_CLARIFICATION")) {
                throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "Only a draft or an expense awaiting clarification can be edited.");
            }
            Fields f = validator.forDraft(ctx.tenantId(), in, today(ctx));
            LocalDateTime now = Wire.utc(clock);
            Rev open = revisions.open(ctx.tenantId(), expenseId).orElse(null);
            int revNo;
            Fields before;
            if (open == null) {
                Rev last = revisions.byNo(ctx.tenantId(), expenseId, h.currentRevisionNo()).orElseThrow(ExpenseService::notFound);
                revNo = last.no() + 1;
                before = last.f();
                revisions.insert(ids.newId(), ctx.tenantId(), expenseId, ctx.membershipId(), revNo, f, now);
            } else {
                revNo = open.no();
                before = open.f();
                revisions.updateDraft(ctx.tenantId(), open.id(), f, now);
            }
            int rows = jdbc.sql("""
                            UPDATE expense SET current_revision_no = :no, updated_at = :now
                            WHERE tenant_id = :t AND id = :id AND row_version = :rv AND status = :status
                            """).param("no", revNo).param("now", now).param("t", ctx.tenantId()).param("id", expenseId)
                    .param("rv", Rows.decodeRowVersion(expectedVersion)).param("status", h.status()).update();
            if (rows == 0) {
                throw stale(null);
            }
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("status", h.status());
            after.put("revisionNo", revNo);
            after.put("changedFields", changed(before, f));
            audit.record(AuditEntry.user(ctx.tenantId(), ctx.userId(), "EXPENSE", expenseId, "EXPENSE_DRAFT_UPDATED").expense(expenseId, revNo).after(after));
        });
        return detail(ctx, expenseId);
    }

    static ApiException stale(String current) {
        return new ApiException(ErrorCode.STALE_VERSION, "The expense was modified by someone else.", List.of(),
                current == null ? Map.of() : Map.of("currentVersion", current));
    }

    /** Names of the fields that differ (description and receipt reference by name only, never by value: 07 section 9.1). */
    static List<String> changed(Fields a, Fields b) {
        List<String> out = new ArrayList<>();
        diff(out, "transactionDate", a == null ? null : a.date(), b.date());
        diff(out, "category", a == null ? null : a.category(), b.category());
        diff(out, "merchant", a == null ? null : a.merchant(), b.merchant());
        BigDecimal x = a == null ? null : a.amount();
        if (x == null ? b.amount() != null : b.amount() == null || x.compareTo(b.amount()) != 0) {
            out.add("amount");
        }
        diff(out, "currency", a == null ? null : a.currency(), b.currency());
        diff(out, "country", a == null ? null : a.country(), b.country());
        diff(out, "description", a == null ? null : a.description(), b.description());
        diff(out, "receiptRef", a == null ? null : a.receiptRef(), b.receiptRef());
        return out;
    }

    private static void diff(List<String> out, String name, Object a, Object b) {
        if (a == null ? b != null : !a.equals(b)) {
            out.add(name);
        }
    }

    /** Fields feeding the assessments: a change in any of them makes a resubmission "material" (07 section 2.1). */
    static boolean material(Fields a, Fields b) {
        return !java.util.Objects.equals(a.date(), b.date()) || !java.util.Objects.equals(a.category(), b.category())
                || !java.util.Objects.equals(a.merchantNorm(), b.merchantNorm()) || a.amount().compareTo(b.amount()) != 0
                || !java.util.Objects.equals(a.currency(), b.currency()) || !java.util.Objects.equals(a.country(), b.country());
    }

    static String descriptionDigest(String d) {
        return d == null ? null : Sha256.hex(d);
    }

    // ----------------------------------------------------------------------------------------------------- read models

    Map<String, Object> detail(TenantContext ctx, UUID expenseId) {
        ExpenseHeader h = visible(ctx, expenseId);
        boolean owner = h.ownerMembershipId().equals(ctx.membershipId());
        int revNo = owner ? h.currentRevisionNo() : h.lastSubmittedRevisionNo();
        Rev r = revisions.byNo(ctx.tenantId(), expenseId, revNo).orElseThrow(ExpenseService::notFound);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", h.id());
        m.put("status", h.status());
        m.put("version", h.version());
        m.put("employeeMembershipId", h.ownerMembershipId());
        m.put("employee", Map.of("displayName", h.ownerDisplayName() == null ? "" : h.ownerDisplayName()));
        m.put("currentRevisionNo", revNo);
        m.put("currentRevision", revisionView(r));
        m.put("createdAt", Wire.ts(h.createdAt()));
        m.put("updatedAt", Wire.ts(h.updatedAt()));
        return m;
    }

    Map<String, Object> revisionView(Rev r) {
        Fields f = r.f();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("revisionNo", r.no());
        m.put("state", r.frozen() ? "FROZEN" : "DRAFT");
        m.put("transactionDate", f.date() == null ? null : f.date().toString());
        m.put("category", f.category());
        m.put("merchant", f.merchant());
        m.put("merchantNormalized", f.merchantNorm());
        m.put("amount", f.amount() == null || f.currency() == null ? null
                : Map.of("amount", currencies.format(f.amount(), f.currency()), "currency", f.currency()));
        m.put("country", f.country());
        m.put("description", f.description());
        m.put("receiptRef", f.receiptRef());
        m.put("submittedAt", Wire.ts(r.submittedAt()));
        m.put("clarificationResponse", r.clarificationResponse());
        m.put("materialChange", r.materialChange());
        m.put("changedFields", r.changedFieldsJson() == null ? null : parseList(r.changedFieldsJson()));
        m.put("orgUnitId", r.orgUnitId());
        m.put("employeeRole", r.employeeRole());
        return m;
    }

    private static List<String> parseList(String json) {
        String body = json.replace("[", "").replace("]", "").replace("\"", "");
        return body.isBlank() ? List.of() : List.of(body.split(","));
    }

    List<Map<String, Object>> revisionList(TenantContext ctx, UUID expenseId) {
        ExpenseHeader h = visible(ctx, expenseId);
        boolean owner = h.ownerMembershipId().equals(ctx.membershipId());
        return revisions.all(ctx.tenantId(), expenseId).stream().filter(r -> owner || r.frozen()).map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("revisionNo", r.no());
            m.put("state", r.frozen() ? "FROZEN" : "DRAFT");
            m.put("submittedAt", Wire.ts(r.submittedAt()));
            return m;
        }).toList();
    }

    Map<String, Object> revision(TenantContext ctx, UUID expenseId, int no) {
        ExpenseHeader h = visible(ctx, expenseId);
        boolean owner = h.ownerMembershipId().equals(ctx.membershipId());
        Rev r = revisions.byNo(ctx.tenantId(), expenseId, no).filter(x -> owner || x.frozen()).orElseThrow(ExpenseService::notFound);
        return revisionView(r);
    }

    record ListFilter(String scope, List<String> status, String category, String from, String to, String employeeMembershipId,
                      String amountMin, String amountMax, Boolean hasViolation, Boolean possibleDuplicate, String riskLevel, String q,
                      Integer page, Integer size, String sort) {}

    PageResponse<Map<String, Object>> list(TenantContext ctx, ListFilter f, HttpServletRequest req) {
        boolean all = "all".equals(f.scope());
        if (f.scope() != null && !f.scope().equals("mine") && !all) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "scope must be mine or all.");
        }
        if (all && !ctx.has(Permission.EXPENSE_READ_ANY)) {
            throw new ApiException(ErrorCode.ACCESS_DENIED, "You do not have permission to perform this action.");
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("t", ctx.tenantId());
        StringBuilder w = new StringBuilder(" WHERE e.tenant_id = :t");
        if (all) {
            w.append(" AND e.status <> 'DRAFT'");
        } else {
            w.append(" AND e.employee_membership_id = :me");
            p.put("me", ctx.membershipId());
        }
        if (!f.status().isEmpty()) {
            w.append(" AND e.status IN (:statuses)");
            p.put("statuses", f.status());
        }
        if (f.category() != null) {
            w.append(" AND r.category_code = :cat");
            p.put("cat", f.category());
        }
        if (f.from() != null) {
            w.append(" AND r.transaction_date >= :from");
            p.put("from", date(f.from()));
        }
        if (f.to() != null) {
            w.append(" AND r.transaction_date <= :to");
            p.put("to", date(f.to()));
        }
        if (f.employeeMembershipId() != null && all) {
            w.append(" AND e.employee_membership_id = :emp");
            p.put("emp", Params.uuidOrNull(f.employeeMembershipId()) == null ? new UUID(0, 0) : Params.uuidOrNull(f.employeeMembershipId()));
        }
        if (f.amountMin() != null) {
            w.append(" AND r.amount >= :amin");
            p.put("amin", decimal(f.amountMin()));
        }
        if (f.amountMax() != null) {
            w.append(" AND r.amount <= :amax");
            p.put("amax", decimal(f.amountMax()));
        }
        if (f.q() != null && !f.q().isBlank()) {
            w.append(" AND r.merchant LIKE :q ESCAPE '\\'");
            p.put("q", "%" + f.q().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (all && Boolean.TRUE.equals(f.hasViolation())) {
            w.append(" AND pa.overall_result = 'VIOLATION'");
        }
        if (all && Boolean.TRUE.equals(f.possibleDuplicate())) {
            w.append(" AND da.status = 'POSSIBLE_DUPLICATE'");
        }
        if (all && f.riskLevel() != null) {
            w.append(" AND ml.risk_level = :risk");
            p.put("risk", f.riskLevel());
        }
        String from = """
                 FROM expense e
                 JOIN expense_revision r ON r.tenant_id = e.tenant_id AND r.expense_id = e.id
                  AND r.revision_no = %s
                 JOIN membership m ON m.tenant_id = e.tenant_id AND m.id = e.employee_membership_id
                 LEFT JOIN user_account u ON u.id = m.user_id
                 LEFT JOIN policy_assessment pa ON pa.tenant_id = r.tenant_id AND pa.revision_id = r.id
                 LEFT JOIN duplicate_assessment da ON da.tenant_id = r.tenant_id AND da.revision_id = r.id
                 LEFT JOIN ml_assessment ml ON ml.tenant_id = r.tenant_id AND ml.revision_id = r.id AND ml.is_active = 1
                """.formatted(all ? "e.last_submitted_revision_no" : "e.current_revision_no");
        int page = Params.page(f.page());
        int size = Params.size(f.size());
        String order = Params.orderBy(f.sort(), Map.of("transactionDate", "r.transaction_date", "submittedAt", "e.last_submitted_at",
                "amount", "r.amount", "status", "e.status", "updatedAt", "e.updated_at"), "e.updated_at DESC") + ", e.id";
        long total = bind(jdbc.sql("SELECT COUNT(*)" + from + w), p).query(Long.class).single();
        List<Map<String, Object>> items = bind(jdbc.sql("""
                        SELECT e.id, e.status, e.row_version, e.current_revision_no, e.last_submitted_revision_no, e.last_submitted_at, e.updated_at,
                               e.employee_membership_id, u.display_name, r.transaction_date, r.category_code, r.merchant, r.amount, r.currency, r.country"""
                + from + w + " ORDER BY " + order + " OFFSET :off ROWS FETCH NEXT :size ROWS ONLY"), p)
                .param("off", page * size).param("size", size).query((rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    String ccy = rs.getString("currency") == null ? null : rs.getString("currency").trim();
                    m.put("id", Rows.uuid(rs, "id"));
                    m.put("status", rs.getString("status"));
                    m.put("version", Rows.rowVersion(rs, "row_version"));
                    m.put("currentRevisionNo", all ? rs.getInt("last_submitted_revision_no") : rs.getInt("current_revision_no"));
                    m.put("employeeMembershipId", Rows.uuid(rs, "employee_membership_id"));
                    m.put("employee", Map.of("displayName", rs.getString("display_name") == null ? "" : rs.getString("display_name")));
                    LocalDate d = rs.getObject("transaction_date", LocalDate.class);
                    m.put("transactionDate", d == null ? null : d.toString());
                    m.put("category", rs.getString("category_code"));
                    m.put("merchant", rs.getString("merchant"));
                    m.put("amount", rs.getBigDecimal("amount") == null || ccy == null ? null
                            : Map.of("amount", currencies.format(rs.getBigDecimal("amount"), ccy), "currency", ccy));
                    m.put("country", rs.getString("country") == null ? null : rs.getString("country").trim());
                    m.put("submittedAt", Wire.ts(Rows.ts(rs, "last_submitted_at")));
                    m.put("updatedAt", Wire.ts(Rows.ts(rs, "updated_at")));
                    return m;
                }).list();
        return PageResponse.of(items, page, size, total);
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec s, Map<String, Object> p) {
        for (var e : p.entrySet()) {
            s = s.param(e.getKey(), e.getValue());
        }
        return s;
    }

    private static LocalDate date(String s) {
        try {
            return LocalDate.parse(s);
        } catch (java.time.format.DateTimeParseException e) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "Dates must be YYYY-MM-DD.");
        }
    }

    private static BigDecimal decimal(String s) {
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "Amounts must be decimal numbers.");
        }
    }
}
