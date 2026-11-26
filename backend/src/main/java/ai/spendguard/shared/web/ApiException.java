package ai.spendguard.shared.web;

import java.util.List;
import java.util.Map;

/** A business error that maps to exactly one catalogue code. {@code detail} must be safe to show to the caller. */
public class ApiException extends RuntimeException {

    private final ErrorCode code;
    private final transient List<FieldError> errors;
    private final transient Map<String, Object> extra;
    private Integer retryAfterSeconds;

    public ApiException(ErrorCode code, String detail) {
        this(code, detail, List.of(), Map.of());
    }

    public ApiException(ErrorCode code, String detail, List<FieldError> errors, Map<String, Object> extra) {
        super(detail);
        this.code = code;
        this.errors = errors;
        this.extra = extra;
    }

    /** Adds a {@code Retry-After} header (429 / 503). */
    public ApiException retryAfter(int seconds) {
        this.retryAfterSeconds = Math.max(1, seconds);
        return this;
    }

    public Integer retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public ErrorCode code() {
        return code;
    }

    public List<FieldError> errors() {
        return errors;
    }

    /** Code-specific members such as {@code currentVersion} or {@code currentEvidenceToken}. */
    public Map<String, Object> extra() {
        return extra;
    }

    public record FieldError(String field, String code, String message) {}
}
