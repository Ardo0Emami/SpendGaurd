package ai.spendguard.shared.web;

import ai.spendguard.shared.web.ApiException.FieldError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** The single mapping of exceptions to {@code application/problem+json} (03 section 14). */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ProblemDetailsAdvice extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsAdvice.class);
    private static final MediaType PROBLEM_JSON = MediaType.APPLICATION_PROBLEM_JSON;

    private final Problems problems;

    public ProblemDetailsAdvice(Problems problems) {
        this.problems = problems;
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> handleApi(ApiException ex, HttpServletRequest req) {
        ProblemDetail pd = problems.create(ex.code(), ex.getMessage(), req.getRequestURI(), ex.errors(), ex.extra());
        ResponseEntity.BodyBuilder b = ResponseEntity.status(pd.getStatus()).contentType(PROBLEM_JSON);
        if (ex.retryAfterSeconds() != null) {
            b.header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfterSeconds()));
        }
        return b.body(pd);
    }

    @ExceptionHandler(org.springframework.dao.CannotAcquireLockException.class)
    ResponseEntity<Object> handleLock(Exception ex, HttpServletRequest req) {
        log.warn("lock acquisition failed (deadlock victim or timeout)", ex);
        return respond(problems.create(ErrorCode.SERVICE_UNAVAILABLE, "The service is busy; retry shortly.", req.getRequestURI()));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Object> handleAccessDenied(AccessDeniedException ex, HttpServletRequest req) {
        return respond(problems.create(ErrorCode.ACCESS_DENIED, "You do not have permission to perform this action.", req.getRequestURI()));
    }

    @ExceptionHandler({QueryTimeoutException.class, TransientDataAccessResourceException.class})
    ResponseEntity<Object> handleDbUnavailable(Exception ex, HttpServletRequest req) {
        log.warn("database unavailable or timed out", ex);
        return respond(problems.create(ErrorCode.SERVICE_UNAVAILABLE, "The service is temporarily unavailable.", req.getRequestURI()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> handleUnexpected(Exception ex, HttpServletRequest req) {
        // Full cause only in the log; the body carries the code and the correlation id (10 section 2).
        log.error("unhandled exception", ex);
        return respond(problems.create(ErrorCode.INTERNAL_ERROR, null, req.getRequestURI()));
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        List<FieldError> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> new FieldError(fe.getField(), fieldCode(fe.getCode()), fe.getDefaultMessage()))
                .toList();
        return respond(problems.create(ErrorCode.VALIDATION_FAILED, "Validation failed.", path(request), errors, Map.of()));
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        return respond(problems.create(ErrorCode.MALFORMED_REQUEST, "The request body is missing or malformed.", path(request)));
    }

    @Override
    protected ResponseEntity<Object> handleHttpMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex, HttpHeaders headers,
                                                                     HttpStatusCode status, WebRequest request) {
        return respond(problems.create(ErrorCode.UNSUPPORTED_MEDIA_TYPE, "Only application/json is accepted.", path(request)));
    }

    @Override
    protected ResponseEntity<Object> handleHttpRequestMethodNotSupported(HttpRequestMethodNotSupportedException ex,
                                                                         HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return respond(problems.create(ErrorCode.METHOD_NOT_ALLOWED, "Method not allowed.", path(request)));
    }

    @Override
    protected ResponseEntity<Object> handleNoHandlerFoundException(NoHandlerFoundException ex, HttpHeaders headers,
                                                                   HttpStatusCode status, WebRequest request) {
        return notFound(request);
    }

    @Override
    protected ResponseEntity<Object> handleNoResourceFoundException(NoResourceFoundException ex, HttpHeaders headers,
                                                                    HttpStatusCode status, WebRequest request) {
        return notFound(request);
    }

    @Override
    protected ResponseEntity<Object> handleMaxUploadSizeExceededException(MaxUploadSizeExceededException ex, HttpHeaders headers,
                                                                          HttpStatusCode status, WebRequest request) {
        return respond(problems.create(ErrorCode.PAYLOAD_TOO_LARGE, "The request body is too large.", path(request)));
    }

    /** Everything else Spring MVC raises (missing parameter, type mismatch, ...) is a malformed request. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode status, WebRequest request) {
        ErrorCode code = status.is4xxClientError() ? ErrorCode.MALFORMED_REQUEST : ErrorCode.INTERNAL_ERROR;
        if (status.value() == 404) {
            return notFound(request);
        }
        return respond(problems.create(code, "The request could not be processed.", path(request)));
    }

    private ResponseEntity<Object> notFound(WebRequest request) {
        return respond(problems.create(ErrorCode.RESOURCE_NOT_FOUND, "The resource was not found.", path(request)));
    }

    private static ResponseEntity<Object> respond(ProblemDetail pd) {
        return ResponseEntity.status(pd.getStatus()).contentType(PROBLEM_JSON).body(pd);
    }

    private static String path(WebRequest request) {
        return ((ServletWebRequest) request).getRequest().getRequestURI();
    }

    /** Maps Bean Validation constraint names to the field-level codes of Doc/10 section 2. */
    private static String fieldCode(String constraint) {
        if (constraint == null) {
            return "INVALID_FORMAT";
        }
        return switch (constraint) {
            case "NotNull", "NotBlank", "NotEmpty" -> "REQUIRED";
            case "Size", "Max" -> "TOO_LONG";
            case "Min" -> "OUT_OF_RANGE";
            case "Positive", "PositiveOrZero" -> "NOT_POSITIVE";
            default -> "INVALID_FORMAT";
        };
    }
}
