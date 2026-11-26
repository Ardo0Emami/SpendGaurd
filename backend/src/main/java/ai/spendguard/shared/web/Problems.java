package ai.spendguard.shared.web;

import ai.spendguard.shared.web.ApiException.FieldError;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

/** Builds RFC 9457 bodies of Doc/10 section 2 (single factory shared by the MVC advice and the security handlers). */
@Component
public class Problems {

    private final Clock clock;

    public Problems(Clock clock) {
        this.clock = clock;
    }

    public ProblemDetail create(ErrorCode code, String detail, String instance) {
        return create(code, detail, instance, List.of(), Map.of());
    }

    public ProblemDetail create(ErrorCode code, String detail, String instance, List<FieldError> errors,
                                Map<String, Object> extra) {
        ProblemDetail pd = ProblemDetail.forStatus(code.status());
        pd.setType(java.net.URI.create(code.typeUri()));
        pd.setTitle(code.title());
        // 500 bodies carry only the code and the correlation id (10 section 2).
        if (code != ErrorCode.INTERNAL_ERROR && detail != null) {
            pd.setDetail(detail);
        }
        if (instance != null) {
            pd.setInstance(java.net.URI.create(sanitizeInstance(instance)));
        }
        pd.setProperty("code", code.name());
        pd.setProperty("correlationId", MDC.get(CorrelationIdFilter.MDC_KEY));
        pd.setProperty("timestamp", clock.instant().toString());
        if (!errors.isEmpty()) {
            pd.setProperty("errors", errors);
        }
        extra.forEach(pd::setProperty);
        return pd;
    }

    private static String sanitizeInstance(String path) {
        return path.replaceAll("[^A-Za-z0-9/._~!$&'()*+,;=:@%-]", "_");
    }
}
