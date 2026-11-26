package ai.spendguard.policy.internal;

import ai.spendguard.audit.AuditEntry;
import ai.spendguard.audit.AuditService;
import ai.spendguard.shared.crypto.Sha256;
import ai.spendguard.shared.db.Applock;
import ai.spendguard.shared.db.Rows;
import ai.spendguard.shared.id.IdGenerator;
import ai.spendguard.shared.money.CurrencyCatalog;
import ai.spendguard.shared.time.Wire;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ApiException.FieldError;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.PageResponse;
import ai.spendguard.shared.web.Params;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Policies, their versions and rules (10 section 3.4; semantics and publish validation owned by Doc/06 section 8). */
@Service
class PolicyService {

    record MoneyIn(String amount, String currency) {}

    record RuleIn(String category, String country, String employeeRole, String orgUnitId, MoneyIn limit, String id, String version,
                  String expectedVersion) {}

    private record Parsed(String category, String country, String role, UUID orgUnit, BigDecimal amount, String currency) {
        String key() {
            return category + "|" + country + "|" + role + "|" + orgUnit + "|" + currency;
        }
    }

    private static final Pattern DECIMAL = Pattern.compile("\\d{1,15}(\\.\\d{1,4})?");
    private static final int LOCK_TIMEOUT_MS = 10_000;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;
    private final CurrencyCatalog currencies;
    private final TransactionTemplate tx;

    PolicyService(JdbcClient jdbc, AuditService audit, IdGenerator ids, Clock clock, CurrencyCatalog currencies,
                  PlatformTransactionManager tm) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
        this.currencies = currencies;
        this.tx = new TransactionTemplate(tm);
    }

    // ------------------------------------------------------------------------------------------------------ policies

    PageResponse<Map<String, Object>> list(UUID tenantId, boolean admin, Integer page, Integer size) {
        int p = Params.page(page);
        int s = Params.size(size);
        String where = "p.tenant_id = :t" + (admin ? "" : " AND EXISTS (SELECT 1 FROM policy_version v WHERE v.policy_id = p.id AND v.status = 'PUBLISHED')");
        long total = jdbc.sql("SELECT COUNT(*) FROM policy p WHERE " + where).param("t", tenantId).query(Long.class).single();
        List<Map<String, Object>> items = jdbc.sql("SELECT p.id, p.name, p.description FROM policy p WHERE " + where
                        + " ORDER BY p.name, p.id OFFSET :off ROWS FETCH NEXT :size ROWS ONLY")
                .param("t", tenantId).param("off", p * s).param("size", s)
                .query((rs, i) -> policyView(Rows.uuid(rs, "id"), rs.getString("name"), rs.getString("description"))).list();
        return PageResponse.of(items, p, s, total);
    }

    Map<String, Object> create(UUID tenantId, UUID actor, String name, String description) {
        List<FieldError> errors = new ArrayList<>();
        checkName(name, errors);
        if (description != null && description.length() > 1000) {
            errors.add(new FieldError("description", "TOO_LONG", "Description is limited to 1000 characters."));
        }
        failIf(errors);
        UUID id = ids.newId();
        return tx.execute(st -> {
            try {
                jdbc.sql("INSERT INTO policy (id, tenant_id, name, description, created_by_user_id, created_at) VALUES (:id, :t, :n, :d, :u, :now)")
                        .param("id", id).param("t", tenantId).param("n", name.trim()).param("d", description).param("u", actor)
                        .param("now", Wire.utc(clock)).update();
            } catch (DuplicateKeyException e) {
                throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "A policy with this name already exists.");
            }
            audit.record(AuditEntry.user(tenantId, actor, "POLICY", id, "POLICY_CREATED").after(Map.of("name", name.trim())));
            return policyView(id, name.trim(), description);
        });
    }

    Map<String, Object> get(UUID tenantId, UUID policyId, boolean admin) {
        Map<String, Object> p = findPolicy(tenantId, policyId);
        List<Map<String, Object>> versions = versions(tenantId, policyId, admin, null, true);
        if (!admin && versions.isEmpty()) {
            throw notFound();
        }
        p.put("versions", versions);
        return p;
    }

    Map<String, Object> patch(UUID tenantId, UUID actor, UUID policyId, String name, String description, String expectedVersion) {
        return tx.execute(st -> {
            Map<String, Object> cur = findPolicy(tenantId, policyId);
            if (!cur.get("version").equals(expectedVersion)) {
                throw new ApiException(ErrorCode.STALE_VERSION, "The policy was modified by someone else.", List.of(),
                        Map.of("currentVersion", cur.get("version")));
            }
            List<FieldError> errors = new ArrayList<>();
            if (name != null) {
                checkName(name, errors);
            }
            failIf(errors);
            String newName = name == null ? (String) cur.get("name") : name.trim();
            String newDesc = description == null ? (String) cur.get("description") : description;
            try {
                jdbc.sql("UPDATE policy SET name = :n, description = :d WHERE tenant_id = :t AND id = :id")
                        .param("n", newName).param("d", newDesc).param("t", tenantId).param("id", policyId).update();
            } catch (DuplicateKeyException e) {
                throw new ApiException(ErrorCode.DUPLICATE_RESOURCE, "A policy with this name already exists.");
            }
            audit.record(AuditEntry.user(tenantId, actor, "POLICY", policyId, "POLICY_UPDATED")
                    .before(Map.of("name", cur.get("name"))).after(Map.of("name", newName)));
            return policyView(policyId, newName, newDesc);
        });
    }

    // ------------------------------------------------------------------------------------------------------ versions

    List<Map<String, Object>> versions(UUID tenantId, UUID policyId, boolean admin, List<String> statuses, boolean withRules) {
        findPolicy(tenantId, policyId);
        List<Map<String, Object>> out = new ArrayList<>(jdbc.sql(VERSION_SQL + " WHERE pv.tenant_id = :t AND pv.policy_id = :p ORDER BY pv.version_no")
                .param("t", tenantId).param("p", policyId).query((rs, i) -> versionRow(rs)).list());
        out.removeIf(v -> (!admin && !"PUBLISHED".equals(v.get("status"))) || (statuses != null && !statuses.isEmpty() && !statuses.contains(v.get("status"))));
        if (withRules) {
            out.forEach(v -> v.put("rules", rules(tenantId, (UUID) v.get("id"))));
        }
        out.forEach(this::clean);
        return out;
    }

    Map<String, Object> version(UUID tenantId, UUID policyId, UUID versionId, boolean admin) {
        Map<String, Object> v = findVersion(tenantId, policyId, versionId);
        if (!admin && !"PUBLISHED".equals(v.get("status"))) {
            throw notFound();
        }
        v.put("rules", rules(tenantId, versionId));
        return clean(v);
    }

    Map<String, Object> createDraft(UUID tenantId, UUID actor, UUID policyId, String effectiveFrom, String copyFromVersionId) {
        List<FieldError> errors = new ArrayList<>();
        LocalDate date = effectiveFrom == null ? null : parseDate(effectiveFrom, "effectiveFrom", errors);
        failIf(errors);
        UUID copyFrom = copyFromVersionId == null ? null : Params.uuidOrNull(copyFromVersionId);
        return tx.execute(st -> {
            findPolicy(tenantId, policyId);
            // the policy row is the serialization point for "one open draft" and the version number
            jdbc.sql("SELECT id FROM policy WITH (UPDLOCK, READCOMMITTEDLOCK) WHERE tenant_id = :t AND id = :id")
                    .param("t", tenantId).param("id", policyId).query(String.class).optional();
            if (count("SELECT COUNT(*) FROM policy_version WHERE policy_id = :p AND status = 'DRAFT'", Map.of("p", policyId)) > 0) {
                throw new ApiException(ErrorCode.POLICY_DRAFT_EXISTS, "The policy already has an open draft.");
            }
            if (copyFromVersionId != null && (copyFrom == null || count("SELECT COUNT(*) FROM policy_version WHERE tenant_id = :t AND policy_id = :p AND id = :v",
                    Map.of("t", tenantId, "p", policyId, "v", copyFrom)) == 0)) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                        List.of(new FieldError("copyFromVersionId", "UNKNOWN_REFERENCE", "The version to copy does not exist.")), Map.of());
            }
            int no = jdbc.sql("SELECT COALESCE(MAX(version_no), 0) + 1 FROM policy_version WHERE policy_id = :p").param("p", policyId)
                    .query(Integer.class).single();
            UUID id = ids.newId();
            LocalDateTime now = Wire.utc(clock);
            jdbc.sql("""
                            INSERT INTO policy_version (id, tenant_id, policy_id, version_no, status, effective_from, created_by_user_id, created_at, updated_at)
                            VALUES (:id, :t, :p, :no, 'DRAFT', :d, :u, :now, :now)
                            """).param("id", id).param("t", tenantId).param("p", policyId).param("no", no).param("d", date)
                    .param("u", actor).param("now", now).update();
            int copied = 0;
            if (copyFrom != null) {
                copied = jdbc.sql("""
                                INSERT INTO policy_rule (id, tenant_id, policy_version_id, sort_order, name, category_code, country_code,
                                    employee_role_code, org_unit_id, limit_amount, limit_currency, created_at)
                                SELECT NEWID(), tenant_id, :new, sort_order, name, category_code, country_code, employee_role_code,
                                       org_unit_id, limit_amount, limit_currency, :now
                                FROM policy_rule WHERE tenant_id = :t AND policy_version_id = :old
                                """).param("new", id).param("now", now).param("t", tenantId).param("old", copyFrom).update();
            }
            audit.record(AuditEntry.user(tenantId, actor, "POLICY_VERSION", id, "POLICY_DRAFT_CREATED")
                    .after(draftSummary(no, date, copied)));
            return version(tenantId, policyId, id, true);
        });
    }

    Map<String, Object> replaceDraft(UUID tenantId, UUID actor, UUID policyId, UUID versionId, String effectiveFrom, List<RuleIn> rules,
                                     String expectedVersion) {
        return tx.execute(st -> {
            Map<String, Object> cur = lockDraft(tenantId, policyId, versionId, expectedVersion);
            List<FieldError> errors = new ArrayList<>();
            LocalDate date = effectiveFrom == null ? null : parseDate(effectiveFrom, "effectiveFrom", errors);
            List<Parsed> parsed = validate(tenantId, rules == null ? List.of() : rules, errors);
            failIf(errors);
            touch(tenantId, versionId, date, expectedVersion);
            jdbc.sql("DELETE FROM policy_rule WHERE tenant_id = :t AND policy_version_id = :v").param("t", tenantId).param("v", versionId).update();
            int order = 1;
            for (Parsed p : parsed) {
                insertRule(tenantId, versionId, order++, p);
            }
            audit.record(AuditEntry.user(tenantId, actor, "POLICY_VERSION", versionId, "POLICY_DRAFT_UPDATED")
                    .before(Map.of("ruleCount", cur.get("_ruleCount"))).after(draftSummary((Integer) cur.get("versionNo"), date, parsed.size())));
            return version(tenantId, policyId, versionId, true);
        });
    }

    void deleteDraft(UUID tenantId, UUID actor, UUID policyId, UUID versionId) {
        tx.executeWithoutResult(st -> {
            Map<String, Object> cur = findVersion(tenantId, policyId, versionId);
            if (!"DRAFT".equals(cur.get("status"))) {
                throw new ApiException(ErrorCode.POLICY_VERSION_IMMUTABLE, "A published version cannot be deleted.");
            }
            jdbc.sql("DELETE FROM policy_rule WHERE tenant_id = :t AND policy_version_id = :v").param("t", tenantId).param("v", versionId).update();
            jdbc.sql("DELETE FROM policy_version WHERE tenant_id = :t AND id = :v AND status = 'DRAFT'").param("t", tenantId).param("v", versionId).update();
            audit.record(AuditEntry.user(tenantId, actor, "POLICY_VERSION", versionId, "POLICY_DRAFT_UPDATED")
                    .after(Map.of("status", "DELETED")));
        });
    }

    // ------------------------------------------------------------------------------------------------------ single rules

    Map<String, Object> addRule(UUID tenantId, UUID actor, UUID policyId, UUID versionId, RuleIn rule) {
        return tx.execute(st -> {
            Map<String, Object> cur = findVersion(tenantId, policyId, versionId);
            requireDraft(cur);
            List<FieldError> errors = new ArrayList<>();
            List<Parsed> all = new ArrayList<>(existing(tenantId, versionId));
            List<Parsed> one = validate(tenantId, List.of(rule), errors);
            failIf(errors);
            if (all.stream().anyMatch(p -> p.key().equals(one.get(0).key()))) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                        List.of(new FieldError("rule", "INVALID_RULE", "An identical rule already exists in this version.")), Map.of());
            }
            int order = jdbc.sql("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM policy_rule WHERE policy_version_id = :v").param("v", versionId)
                    .query(Integer.class).single();
            UUID id = insertRule(tenantId, versionId, order, one.get(0));
            touchRow(tenantId, versionId);
            audit.record(AuditEntry.user(tenantId, actor, "POLICY_VERSION", versionId, "POLICY_DRAFT_UPDATED")
                    .after(draftSummary((Integer) cur.get("versionNo"), (LocalDate) cur.get("_date"), all.size() + 1)));
            return rule(tenantId, id);
        });
    }

    Map<String, Object> updateRule(UUID tenantId, UUID actor, UUID policyId, UUID versionId, UUID ruleId, RuleIn rule) {
        return tx.execute(st -> {
            Map<String, Object> cur = findVersion(tenantId, policyId, versionId);
            requireDraft(cur);
            Map<String, Object> old = rule(tenantId, ruleId, versionId);
            if (!old.get("version").equals(rule.expectedVersion())) {
                throw new ApiException(ErrorCode.STALE_VERSION, "The rule was modified by someone else.", List.of(),
                        Map.of("currentVersion", old.get("version")));
            }
            List<FieldError> errors = new ArrayList<>();
            Parsed p = validate(tenantId, List.of(rule), errors).stream().findFirst().orElse(null);
            failIf(errors);
            try {
                jdbc.sql("""
                                UPDATE policy_rule SET category_code = :c, country_code = :co, employee_role_code = :r, org_unit_id = :o,
                                       limit_amount = :a, limit_currency = :cur WHERE tenant_id = :t AND id = :id
                                """).param("c", p.category()).param("co", p.country()).param("r", p.role()).param("o", p.orgUnit())
                        .param("a", p.amount()).param("cur", p.currency()).param("t", tenantId).param("id", ruleId).update();
            } catch (DuplicateKeyException e) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                        List.of(new FieldError("rule", "INVALID_RULE", "An identical rule already exists in this version.")), Map.of());
            }
            touchRow(tenantId, versionId);
            audit.record(AuditEntry.user(tenantId, actor, "POLICY_VERSION", versionId, "POLICY_DRAFT_UPDATED")
                    .after(draftSummary((Integer) cur.get("versionNo"), (LocalDate) cur.get("_date"), (Integer) cur.get("_ruleCount"))));
            return rule(tenantId, ruleId);
        });
    }

    void deleteRule(UUID tenantId, UUID actor, UUID policyId, UUID versionId, UUID ruleId) {
        tx.executeWithoutResult(st -> {
            Map<String, Object> cur = findVersion(tenantId, policyId, versionId);
            requireDraft(cur);
            rule(tenantId, ruleId, versionId);
            jdbc.sql("DELETE FROM policy_rule WHERE tenant_id = :t AND id = :id").param("t", tenantId).param("id", ruleId).update();
            touchRow(tenantId, versionId);
            audit.record(AuditEntry.user(tenantId, actor, "POLICY_VERSION", versionId, "POLICY_DRAFT_UPDATED")
                    .after(draftSummary((Integer) cur.get("versionNo"), (LocalDate) cur.get("_date"), (Integer) cur.get("_ruleCount") - 1)));
        });
    }

    // ------------------------------------------------------------------------------------------------------ publish

    /** Doc/06 section 8; a rejected publish is audited as a FAILURE event (written after the rollback). */
    Map<String, Object> publish(UUID tenantId, UUID actor, java.time.ZoneId zone, UUID policyId, UUID versionId, String expectedVersion) {
        try {
            return tx.execute(st -> doPublish(tenantId, actor, zone, policyId, versionId, expectedVersion));
        } catch (ApiException e) {
            if (e.code().name().startsWith("POLICY_") || e.code() == ErrorCode.VALIDATION_FAILED) {
                audit.recordIndependent(AuditEntry.user(tenantId, actor, "POLICY_VERSION", versionId, "POLICY_VERSION_PUBLISHED")
                        .outcome(AuditEntry.Outcome.FAILURE).details(Map.of("errorCodes", List.of(e.code().name()))));
            }
            throw e;
        }
    }

    private Map<String, Object> doPublish(UUID tenantId, UUID actor, java.time.ZoneId zone, UUID policyId, UUID versionId, String expectedVersion) {
        findPolicy(tenantId, policyId);
        if (!Applock.tryExclusive(jdbc, "policy-publish:" + policyId, LOCK_TIMEOUT_MS)) {
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE, "The policy is being published by someone else; retry shortly.").retryAfter(1);
        }
        Map<String, Object> cur = findVersion(tenantId, policyId, versionId);
        if (!cur.get("version").equals(expectedVersion)) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The policy version was modified by someone else.", List.of(),
                    Map.of("currentVersion", cur.get("version")));
        }
        if (!"DRAFT".equals(cur.get("status"))) {
            throw new ApiException(ErrorCode.POLICY_VERSION_NOT_DRAFT, "Only a draft can be published.");
        }
        LocalDate date = (LocalDate) cur.get("_date");
        if (date == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.",
                    List.of(new FieldError("effectiveFrom", "REQUIRED", "An effective date is required to publish.")), Map.of());
        }
        if ((Integer) cur.get("_ruleCount") == 0) {
            throw new ApiException(ErrorCode.POLICY_VERSION_EMPTY, "A version without rules cannot be published.");
        }
        List<FieldError> errors = new ArrayList<>();
        validateStored(tenantId, versionId, errors);
        failIf(errors);
        LocalDate latest = jdbc.sql("SELECT MAX(effective_from) FROM policy_version WHERE policy_id = :p AND status = 'PUBLISHED'")
                .param("p", policyId).query((rs, i) -> rs.getObject(1, LocalDate.class)).optional().orElse(null);
        if (latest != null) {
            if (!date.isAfter(latest)) {
                throw new ApiException(ErrorCode.POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST, "The effective date must be after the latest published version.");
            }
            LocalDate today = clock.instant().atZone(zone).toLocalDate();
            if (date.isBefore(today)) {
                throw new ApiException(ErrorCode.POLICY_EFFECTIVE_DATE_IN_PAST, "The effective date cannot be in the past.");
            }
        }
        int rows;
        try {
            rows = jdbc.sql("""
                            UPDATE policy_version SET status = 'PUBLISHED', published_at = :now, published_by_user_id = :u, updated_at = :now
                            WHERE tenant_id = :t AND id = :id AND status = 'DRAFT' AND row_version = :rv
                            """).param("now", Wire.utc(clock)).param("u", actor).param("t", tenantId).param("id", versionId)
                    .param("rv", Rows.decodeRowVersion(expectedVersion)).update();
        } catch (DuplicateKeyException e) {
            throw new ApiException(ErrorCode.POLICY_VERSION_OVERLAP, "Another version with this effective date was published concurrently.");
        } catch (DataIntegrityViolationException e) {
            throw new ApiException(ErrorCode.POLICY_VERSION_OVERLAP, "Another version with this effective date was published concurrently.");
        } catch (org.springframework.jdbc.UncategorizedSQLException e) {
            if (String.valueOf(e.getMessage()).contains("effective_from must be after")) {
                throw new ApiException(ErrorCode.POLICY_VERSION_OVERLAP, "Another version with this effective date was published concurrently.");
            }
            throw e;
        }
        if (rows == 0) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The policy version was modified by someone else.");
        }
        audit.record(AuditEntry.user(tenantId, actor, "POLICY_VERSION", versionId, "POLICY_VERSION_PUBLISHED")
                .before(Map.of("status", "DRAFT"))
                .after(Map.of("status", "PUBLISHED", "effectiveFrom", date.toString(), "versionNo", cur.get("versionNo"),
                        "ruleCount", cur.get("_ruleCount"), "rulesHash", rulesHash(tenantId, versionId))));
        return version(tenantId, policyId, versionId, true);
    }

    // ------------------------------------------------------------------------------------------------------ validation

    private List<Parsed> validate(UUID tenantId, List<RuleIn> rules, List<FieldError> errors) {
        List<Parsed> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < rules.size(); i++) {
            RuleIn r = rules.get(i);
            String path = "rules[" + i + "]";
            int before = errors.size();
            BigDecimal amount = null;
            String currency = null;
            if (r.limit() == null) {
                errors.add(new FieldError(path + ".limit", "REQUIRED", "A limit is required."));
            } else {
                currency = r.limit().currency();
                var cur = currencies.find(currency);
                if (currency == null || cur.isEmpty() || !cur.get().supported()) {
                    errors.add(new FieldError(path + ".limit.currency", "UNSUPPORTED_CURRENCY", "The currency is not supported."));
                }
                String a = r.limit().amount();
                if (a == null || !DECIMAL.matcher(a).matches()) {
                    errors.add(new FieldError(path + ".limit.amount", "INVALID_FORMAT", "The limit must be a positive decimal with at most 4 fraction digits."));
                } else {
                    amount = new BigDecimal(a);
                    if (amount.signum() <= 0) {
                        errors.add(new FieldError(path + ".limit.amount", "NOT_POSITIVE", "The limit must be greater than zero."));
                    } else if (cur.isPresent() && amount.stripTrailingZeros().scale() > cur.get().minorUnits()) {
                        errors.add(new FieldError(path + ".limit.amount", "INVALID_SCALE",
                                currency + " allows at most " + cur.get().minorUnits() + " decimal places."));
                    }
                }
            }
            if (r.category() != null && !exists("SELECT COUNT(*) FROM expense_category WHERE tenant_id = :t AND code = :v AND is_active = 1", tenantId, r.category())) {
                errors.add(new FieldError(path + ".category", "UNKNOWN_REFERENCE", "The category is not defined in this tenant."));
            }
            if (r.country() != null && jdbc.sql("SELECT COUNT(*) FROM country WHERE code = :v").param("v", r.country()).query(Integer.class).single() == 0) {
                errors.add(new FieldError(path + ".country", "UNKNOWN_REFERENCE", "The country is not an ISO 3166-1 alpha-2 code."));
            }
            if (r.employeeRole() != null && !exists("SELECT COUNT(*) FROM employee_role WHERE tenant_id = :t AND code = :v AND is_active = 1", tenantId, r.employeeRole())) {
                errors.add(new FieldError(path + ".employeeRole", "UNKNOWN_REFERENCE", "The employee role is not defined in this tenant."));
            }
            UUID orgUnit = null;
            if (r.orgUnitId() != null) {
                orgUnit = Params.uuidOrNull(r.orgUnitId());
                if (orgUnit == null || count("SELECT COUNT(*) FROM org_unit WHERE tenant_id = :t AND id = :v AND is_active = 1", Map.of("t", tenantId, "v", orgUnit)) == 0) {
                    errors.add(new FieldError(path + ".orgUnitId", "UNKNOWN_REFERENCE", "The organisation unit is not defined in this tenant."));
                }
            }
            if (errors.size() == before) {
                Parsed p = new Parsed(r.category(), r.country(), r.employeeRole(), orgUnit, amount, currency);
                if (!seen.add(p.key())) {
                    errors.add(new FieldError(path, "INVALID_RULE", "An identical rule (same scope and currency) already exists in this version."));
                }
                out.add(p);
            }
        }
        return out;
    }

    /** Re-validation of the stored rules at publish time (a category may have been deactivated since the draft was saved). */
    private void validateStored(UUID tenantId, UUID versionId, List<FieldError> errors) {
        List<RuleIn> rules = rules(tenantId, versionId).stream().map(m -> {
            @SuppressWarnings("unchecked") Map<String, Object> lim = (Map<String, Object>) m.get("limit");
            return new RuleIn((String) m.get("category"), (String) m.get("country"), (String) m.get("employeeRole"),
                    m.get("orgUnitId") == null ? null : m.get("orgUnitId").toString(),
                    new MoneyIn((String) lim.get("amount"), (String) lim.get("currency")), null, null, null);
        }).toList();
        validate(tenantId, rules, errors);
    }

    private boolean exists(String sql, UUID tenantId, String value) {
        return jdbc.sql(sql).param("t", tenantId).param("v", value).query(Integer.class).single() > 0;
    }

    private int count(String sql, Map<String, Object> params) {
        var q = jdbc.sql(sql);
        for (var e : params.entrySet()) {
            q = q.param(e.getKey(), e.getValue());
        }
        return q.query(Integer.class).single();
    }

    // ------------------------------------------------------------------------------------------------------ helpers

    private static final String VERSION_SQL = """
            SELECT pv.id, pv.policy_id, pv.version_no, pv.status, pv.effective_from, pv.row_version, pv.published_at, u.display_name,
                   (SELECT COUNT(*) FROM policy_rule r WHERE r.policy_version_id = pv.id) AS rule_count
            FROM policy_version pv LEFT JOIN user_account u ON u.id = pv.published_by_user_id""";

    private Map<String, Object> versionRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        LocalDate d = rs.getObject("effective_from", LocalDate.class);
        m.put("id", Rows.uuid(rs, "id"));
        m.put("policyId", Rows.uuid(rs, "policy_id"));
        m.put("versionNo", rs.getInt("version_no"));
        m.put("status", rs.getString("status"));
        m.put("effectiveFrom", d == null ? null : d.toString());
        m.put("version", Rows.rowVersion(rs, "row_version"));
        m.put("publishedAt", Wire.ts(Rows.ts(rs, "published_at")));
        m.put("publishedBy", rs.getString("display_name") == null ? null : Map.of("displayName", rs.getString("display_name")));
        m.put("_date", d);
        m.put("_ruleCount", rs.getInt("rule_count"));
        return m;
    }

    private Map<String, Object> findVersion(UUID tenantId, UUID policyId, UUID versionId) {
        Map<String, Object> v = jdbc.sql(VERSION_SQL + " WHERE pv.tenant_id = :t AND pv.policy_id = :p AND pv.id = :v")
                .param("t", tenantId).param("p", policyId).param("v", versionId).query((rs, i) -> versionRow(rs)).optional()
                .orElseThrow(PolicyService::notFound);
        return v;
    }

    /** Public view of a version: internal keys removed. */
    private Map<String, Object> clean(Map<String, Object> v) {
        v.remove("_date");
        v.remove("_ruleCount");
        return v;
    }

    private Map<String, Object> lockDraft(UUID tenantId, UUID policyId, UUID versionId, String expectedVersion) {
        Map<String, Object> cur = findVersion(tenantId, policyId, versionId);
        if (!"DRAFT".equals(cur.get("status"))) {
            throw new ApiException(ErrorCode.POLICY_VERSION_IMMUTABLE, "A published version cannot be changed.");
        }
        if (!cur.get("version").equals(expectedVersion)) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The draft was modified by someone else.", List.of(),
                    Map.of("currentVersion", cur.get("version")));
        }
        return cur;
    }

    private static void requireDraft(Map<String, Object> cur) {
        if (!"DRAFT".equals(cur.get("status"))) {
            throw new ApiException(ErrorCode.POLICY_VERSION_IMMUTABLE, "A published version cannot be changed.");
        }
    }

    private void touch(UUID tenantId, UUID versionId, LocalDate date, String expectedVersion) {
        int rows = jdbc.sql("UPDATE policy_version SET effective_from = :d, updated_at = :now WHERE tenant_id = :t AND id = :id AND status = 'DRAFT' AND row_version = :rv")
                .param("d", date).param("now", Wire.utc(clock)).param("t", tenantId).param("id", versionId)
                .param("rv", Rows.decodeRowVersion(expectedVersion)).update();
        if (rows == 0) {
            throw new ApiException(ErrorCode.STALE_VERSION, "The draft was modified by someone else.");
        }
    }

    private void touchRow(UUID tenantId, UUID versionId) {
        jdbc.sql("UPDATE policy_version SET updated_at = :now WHERE tenant_id = :t AND id = :id").param("now", Wire.utc(clock))
                .param("t", tenantId).param("id", versionId).update();
    }

    private UUID insertRule(UUID tenantId, UUID versionId, int order, Parsed p) {
        UUID id = ids.newId();
        jdbc.sql("""
                        INSERT INTO policy_rule (id, tenant_id, policy_version_id, sort_order, category_code, country_code, employee_role_code,
                            org_unit_id, limit_amount, limit_currency, created_at)
                        VALUES (:id, :t, :v, :o, :c, :co, :r, :ou, :a, :cur, :now)
                        """).param("id", id).param("t", tenantId).param("v", versionId).param("o", order).param("c", p.category())
                .param("co", p.country()).param("r", p.role()).param("ou", p.orgUnit()).param("a", p.amount()).param("cur", p.currency())
                .param("now", Wire.utc(clock)).update();
        return id;
    }

    private List<Parsed> existing(UUID tenantId, UUID versionId) {
        return jdbc.sql("SELECT category_code, country_code, employee_role_code, org_unit_id, limit_amount, limit_currency FROM policy_rule WHERE tenant_id = :t AND policy_version_id = :v")
                .param("t", tenantId).param("v", versionId)
                .query((rs, i) -> new Parsed(rs.getString(1), rs.getString(2) == null ? null : rs.getString(2).trim(), rs.getString(3),
                        Rows.uuid(rs, "org_unit_id"), rs.getBigDecimal(5), rs.getString(6).trim())).list();
    }

    private static final String RULE_SQL = """
            SELECT id, sort_order, category_code, country_code, employee_role_code, org_unit_id, limit_amount, limit_currency
            FROM policy_rule""";

    private Map<String, Object> ruleMap(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        String ccy = rs.getString("limit_currency").trim();
        BigDecimal amount = rs.getBigDecimal("limit_amount");
        String country = rs.getString("country_code") == null ? null : rs.getString("country_code").trim();
        m.put("id", Rows.uuid(rs, "id"));
        m.put("category", rs.getString("category_code"));
        m.put("country", country);
        m.put("employeeRole", rs.getString("employee_role_code"));
        m.put("orgUnitId", Rows.uuid(rs, "org_unit_id"));
        m.put("limit", Map.of("amount", currencies.format(amount, ccy), "currency", ccy));
        m.put("sortOrder", rs.getInt("sort_order"));
        m.put("version", Sha256.hex(m.get("category") + "|" + country + "|" + m.get("employeeRole") + "|" + m.get("orgUnitId") + "|"
                + amount.toPlainString() + "|" + ccy + "|" + rs.getInt("sort_order")).substring(0, 16));
        return m;
    }

    private List<Map<String, Object>> rules(UUID tenantId, UUID versionId) {
        return jdbc.sql(RULE_SQL + " WHERE tenant_id = :t AND policy_version_id = :v ORDER BY sort_order, id")
                .param("t", tenantId).param("v", versionId).query((rs, i) -> ruleMap(rs)).list();
    }

    private Map<String, Object> rule(UUID tenantId, UUID ruleId) {
        return jdbc.sql(RULE_SQL + " WHERE tenant_id = :t AND id = :id").param("t", tenantId).param("id", ruleId)
                .query((rs, i) -> ruleMap(rs)).optional().orElseThrow(PolicyService::notFound);
    }

    private Map<String, Object> rule(UUID tenantId, UUID ruleId, UUID versionId) {
        return jdbc.sql(RULE_SQL + " WHERE tenant_id = :t AND id = :id AND policy_version_id = :v").param("t", tenantId)
                .param("id", ruleId).param("v", versionId).query((rs, i) -> ruleMap(rs)).optional().orElseThrow(PolicyService::notFound);
    }

    private String rulesHash(UUID tenantId, UUID versionId) {
        return Sha256.hex(rules(tenantId, versionId).stream().map(r -> String.valueOf(r.get("version"))).toList().toString());
    }

    private Map<String, Object> findPolicy(UUID tenantId, UUID policyId) {
        return jdbc.sql("SELECT id, name, description FROM policy WHERE tenant_id = :t AND id = :id").param("t", tenantId).param("id", policyId)
                .query((rs, i) -> policyView(Rows.uuid(rs, "id"), rs.getString("name"), rs.getString("description"))).optional()
                .orElseThrow(PolicyService::notFound);
    }

    private static Map<String, Object> policyView(UUID id, String name, String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("description", description);
        m.put("version", Sha256.hex(name + "|" + description).substring(0, 16));
        return m;
    }

    private static Map<String, Object> draftSummary(Integer versionNo, LocalDate date, int ruleCount) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "DRAFT");
        m.put("versionNo", versionNo);
        m.put("effectiveFrom", date == null ? null : date.toString());
        m.put("ruleCount", ruleCount);
        return m;
    }

    private static LocalDate parseDate(String s, String field, List<FieldError> errors) {
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            errors.add(new FieldError(field, "INVALID_DATE", "Not a valid ISO-8601 calendar date (YYYY-MM-DD)."));
            return null;
        }
    }

    private static void checkName(String name, List<FieldError> errors) {
        if (name == null || name.isBlank() || name.length() > 150) {
            errors.add(new FieldError("name", "REQUIRED", "Name is required (max 150 characters)."));
        }
    }

    private static void failIf(List<FieldError> errors) {
        if (!errors.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Validation failed.", errors, Map.of());
        }
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
    }
}
