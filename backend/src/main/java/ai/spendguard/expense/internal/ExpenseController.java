package ai.spendguard.expense.internal;

import ai.spendguard.expense.internal.ExpenseValidator.Input;
import ai.spendguard.expense.internal.ExpenseValidator.MoneyIn;
import ai.spendguard.shared.idempotency.IdempotencyService;
import ai.spendguard.shared.idempotency.IdempotencyService.Result;
import ai.spendguard.shared.security.Authorizer;
import ai.spendguard.shared.security.Permission;
import ai.spendguard.shared.security.TenantContext;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.ErrorCode;
import ai.spendguard.shared.web.Params;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Expenses, drafts, revisions and submission (Doc/10 section 3.5). */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/expenses")
class ExpenseController {

    record UpdateBody(String transactionDate, String category, String merchant, MoneyIn amount, String country, String description,
                      String receiptRef, @NotBlank String expectedVersion) {
        Input input() {
            return new Input(transactionDate, category, merchant, amount, country, description, receiptRef);
        }
    }

    record SubmitBody(@NotBlank String expectedVersion, String clarificationResponse) {}

    private final ExpenseService expenses;
    private final SubmissionService submissions;
    private final IdempotencyService idempotency;
    private final Authorizer authz;
    private final ObjectMapper json;

    ExpenseController(ExpenseService expenses, SubmissionService submissions, IdempotencyService idempotency, Authorizer authz, ObjectMapper json) {
        this.expenses = expenses;
        this.submissions = submissions;
        this.idempotency = idempotency;
        this.authz = authz;
        this.json = json;
    }

    @PostMapping
    ResponseEntity<?> create(@PathVariable String tenantId, @RequestBody Input body,
                             @RequestHeader(value = "Idempotency-Key", required = false) String keyHeader) {
        TenantContext ctx = authz.require(Permission.EXPENSE_CREATE);
        String key = IdempotencyService.requireKey(keyHeader, false);
        if (key == null) {
            Map<String, Object> e = expenses.create(ctx, body);
            return ResponseEntity.created(location(ctx, e.get("id"))).body(e);
        }
        Result r = idempotency.run(ctx.tenantId(), ctx.userId(), "CREATE_EXPENSE", key, idempotency.hash("CREATE_EXPENSE", Map.of(), body),
                201, () -> expenses.create(ctx, body));
        ResponseEntity.BodyBuilder b = ResponseEntity.status(r.status()).contentType(MediaType.APPLICATION_JSON);
        if (r.replayed()) {
            b.header("Idempotent-Replayed", "true");
        }
        try {
            b.header(HttpHeaders.LOCATION, location(ctx, json.readTree(r.body()).get("id").asText()).toString());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return b.body(r.body());
    }

    @GetMapping
    Object list(HttpServletRequest req, @PathVariable String tenantId, @RequestParam(required = false) String scope,
                @RequestParam(required = false) String status, @RequestParam(required = false) String category,
                @RequestParam(required = false) String transactionDateFrom, @RequestParam(required = false) String transactionDateTo,
                @RequestParam(required = false) String employeeMembershipId, @RequestParam(required = false) String amountMin,
                @RequestParam(required = false) String amountMax, @RequestParam(required = false) Boolean hasViolation,
                @RequestParam(required = false) Boolean possibleDuplicate, @RequestParam(required = false) String riskLevel,
                @RequestParam(required = false) String q, @RequestParam(required = false) Integer page,
                @RequestParam(required = false) Integer size, @RequestParam(required = false) String sort) {
        Params.allowOnly(req, "scope", "status", "category", "transactionDateFrom", "transactionDateTo", "employeeMembershipId", "amountMin",
                "amountMax", "hasViolation", "possibleDuplicate", "riskLevel", "q", "page", "size", "sort");
        TenantContext ctx = TenantContext.current();
        if (!ctx.has(Permission.EXPENSE_READ_OWN) && !ctx.has(Permission.EXPENSE_READ_ANY)) {
            authz.require(Permission.EXPENSE_READ_OWN);
        }
        return expenses.list(ctx, new ExpenseService.ListFilter(scope, Params.csv(status), category, transactionDateFrom, transactionDateTo,
                employeeMembershipId, amountMin, amountMax, hasViolation, possibleDuplicate, riskLevel, q, page, size, sort), req);
    }

    @GetMapping("/{expenseId}")
    Map<String, Object> get(@PathVariable String tenantId, @PathVariable String expenseId) {
        TenantContext ctx = TenantContext.current();
        return expenses.detail(ctx, id(expenseId));
    }

    @PutMapping("/{expenseId}")
    Map<String, Object> update(@PathVariable String tenantId, @PathVariable String expenseId, @Valid @RequestBody UpdateBody body) {
        TenantContext ctx = authz.require(Permission.EXPENSE_EDIT_OWN);
        return expenses.update(ctx, id(expenseId), body.input(), body.expectedVersion());
    }

    @PostMapping("/{expenseId}/submit")
    ResponseEntity<String> submit(@PathVariable String tenantId, @PathVariable String expenseId, @Valid @RequestBody SubmitBody body,
                                  @RequestHeader(value = "Idempotency-Key", required = false) String keyHeader) {
        TenantContext ctx = authz.require(Permission.EXPENSE_SUBMIT_OWN);
        String key = IdempotencyService.requireKey(keyHeader, true);
        UUID id = id(expenseId);
        expenses.owned(ctx, id); // scope before replay: a replay never bypasses visibility
        Result r = idempotency.run(ctx.tenantId(), ctx.userId(), "SUBMIT", key,
                idempotency.hash("SUBMIT", Map.of("expenseId", id.toString()), body), 200,
                () -> submissions.submit(ctx, id, body.expectedVersion(), body.clarificationResponse(), IdempotencyService.keyHash(key)));
        ResponseEntity.BodyBuilder b = ResponseEntity.status(HttpStatus.valueOf(r.status())).contentType(MediaType.APPLICATION_JSON);
        if (r.replayed()) {
            b.header("Idempotent-Replayed", "true");
        }
        return b.body(r.body());
    }

    @GetMapping("/{expenseId}/revisions")
    Map<String, Object> revisions(@PathVariable String tenantId, @PathVariable String expenseId) {
        return Map.of("items", expenses.revisionList(TenantContext.current(), id(expenseId)));
    }

    @GetMapping("/{expenseId}/revisions/{revisionNo}")
    Map<String, Object> revision(@PathVariable String tenantId, @PathVariable String expenseId, @PathVariable String revisionNo) {
        int no;
        try {
            no = Integer.parseInt(revisionNo);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
        return expenses.revision(TenantContext.current(), id(expenseId), no);
    }

    private static URI location(TenantContext ctx, Object id) {
        return URI.create("/api/v1/tenants/" + ctx.tenantId() + "/expenses/" + id);
    }

    private static UUID id(String s) {
        UUID id = Params.uuidOrNull(s);
        if (id == null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.");
        }
        return id;
    }
}
