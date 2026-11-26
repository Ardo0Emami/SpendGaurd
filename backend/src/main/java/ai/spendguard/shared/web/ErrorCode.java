package ai.spendguard.shared.web;

import java.util.Locale;
import org.springframework.http.HttpStatus;

/** Problem codes with their HTTP status: the catalogue of Doc/10 section 2.1 (names are verbatim and stable). */
public enum ErrorCode {
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Malformed request"),
    UNKNOWN_PARAMETER(HttpStatus.BAD_REQUEST, "Unknown query parameter"),
    INVALID_SORT(HttpStatus.BAD_REQUEST, "Invalid sort field"),
    INVALID_CURSOR(HttpStatus.BAD_REQUEST, "Invalid cursor"),
    IDEMPOTENCY_KEY_REQUIRED(HttpStatus.BAD_REQUEST, "Idempotency key required"),
    INVALID_IDEMPOTENCY_KEY(HttpStatus.BAD_REQUEST, "Invalid idempotency key"),
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "Authentication required"),
    SESSION_EXPIRED(HttpStatus.UNAUTHORIZED, "Session expired"),
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid credentials"),
    INVALID_TOKEN(HttpStatus.UNAUTHORIZED, "Invalid token"),
    ACCESS_DENIED(HttpStatus.FORBIDDEN, "Access denied"),
    CSRF_TOKEN_INVALID(HttpStatus.FORBIDDEN, "CSRF token invalid"),
    TENANT_SUSPENDED(HttpStatus.FORBIDDEN, "Tenant suspended"),
    SELF_REVIEW_FORBIDDEN(HttpStatus.FORBIDDEN, "Self review forbidden"),
    SCOPE_EXCEEDED(HttpStatus.FORBIDDEN, "Administrative scope exceeded"),
    RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "Resource not found"),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed"),
    PAYLOAD_TOO_LARGE(HttpStatus.PAYLOAD_TOO_LARGE, "Payload too large"),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported media type"),
    STALE_VERSION(HttpStatus.CONFLICT, "The resource was modified by someone else"),
    REVISION_NOT_CURRENT(HttpStatus.CONFLICT, "Revision is not current"),
    EVIDENCE_CHANGED(HttpStatus.CONFLICT, "Evidence changed"),
    INVALID_STATE_TRANSITION(HttpStatus.CONFLICT, "Invalid state transition"),
    DUPLICATE_RESOURCE(HttpStatus.CONFLICT, "Duplicate resource"),
    FEEDBACK_ALREADY_RECORDED(HttpStatus.CONFLICT, "Feedback already recorded"),
    IDEMPOTENCY_IN_PROGRESS(HttpStatus.CONFLICT, "Idempotent request in progress"),
    LAST_TENANT_ADMIN(HttpStatus.CONFLICT, "Last tenant admin"),
    LAST_PLATFORM_ADMIN(HttpStatus.CONFLICT, "Last platform admin"),
    POLICY_VERSION_OVERLAP(HttpStatus.CONFLICT, "Policy version overlap"),
    POLICY_EFFECTIVE_DATE_NOT_AFTER_LATEST(HttpStatus.CONFLICT, "Effective date not after latest version"),
    POLICY_EFFECTIVE_DATE_IN_PAST(HttpStatus.CONFLICT, "Effective date in the past"),
    POLICY_DRAFT_EXISTS(HttpStatus.CONFLICT, "Policy draft exists"),
    POLICY_VERSION_NOT_DRAFT(HttpStatus.CONFLICT, "Policy version is not a draft"),
    POLICY_VERSION_IMMUTABLE(HttpStatus.CONFLICT, "Policy version is immutable"),
    POLICY_VERSION_EMPTY(HttpStatus.CONFLICT, "Policy version has no rules"),
    ORG_UNIT_NOT_EMPTY(HttpStatus.CONFLICT, "Organisation unit not empty"),
    ORG_UNIT_CYCLE(HttpStatus.CONFLICT, "Organisation unit cycle"),
    CATEGORY_IN_USE(HttpStatus.CONFLICT, "Category in use"),
    ML_ASSESSMENT_IN_PROGRESS(HttpStatus.CONFLICT, "ML assessment in progress"),
    ML_ASSESSMENT_NOT_RETRYABLE(HttpStatus.CONFLICT, "ML assessment not retryable"),
    NO_ACTIVE_MODEL(HttpStatus.CONFLICT, "No active model"),
    MODEL_VERIFICATION_FAILED(HttpStatus.CONFLICT, "Model verification failed"),
    MODEL_NOT_ACTIVATABLE(HttpStatus.CONFLICT, "Model not activatable"),
    EXPENSE_NOT_SUBMITTED(HttpStatus.CONFLICT, "Expense not submitted"),
    VALIDATION_FAILED(HttpStatus.UNPROCESSABLE_ENTITY, "Validation failed"),
    NO_CHANGES_ON_RESUBMIT(HttpStatus.UNPROCESSABLE_ENTITY, "No changes on resubmit"),
    ACKNOWLEDGEMENT_REQUIRED(HttpStatus.UNPROCESSABLE_ENTITY, "Acknowledgement required"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_ENTITY, "Idempotency key reused"),
    INVITATION_INVALID(HttpStatus.UNPROCESSABLE_ENTITY, "Invitation invalid"),
    LOGIN_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Login rate limited"),
    EXPLANATION_RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Explanation rate limited"),
    EXPLANATION_BUDGET_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "Explanation budget exceeded"),
    RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Rate limited"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Internal error"),
    BOOTSTRAP_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "Bootstrap busy"),
    DUPLICATE_CHECK_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "Duplicate check busy"),
    SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable");

    private final HttpStatus status;
    private final String title;

    ErrorCode(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }

    /** {@code https://spendguard.example/problems/{code-in-kebab-case}} (10 section 2). */
    public String typeUri() {
        return "https://spendguard.example/problems/" + name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
