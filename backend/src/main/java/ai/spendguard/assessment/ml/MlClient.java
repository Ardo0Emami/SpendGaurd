package ai.spendguard.assessment.ml;

import ai.spendguard.modelregistry.ModelVerifier;
import ai.spendguard.shared.config.SpendGuardProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import org.springframework.stereotype.Component;

/**
 * HTTP client of the ML service (03 section 10, 08 section 5.3.1). No retries inside (the outbox owns them), no exception
 * escapes {@link #score}: every outcome is a {@link Success} or a classified {@link Failure}. Timeouts: connect 2 s, read 10 s.
 */
@Component
public class MlClient implements ModelVerifier {

    public sealed interface Result permits Success, Failure {}

    public record Success(JsonNode body, int httpStatus, int latencyMs) implements Result {}

    /**
     * @param outcome        ml_inference_attempt.outcome
     * @param transientError retry with backoff while attempts remain
     * @param terminalStatus ml_assessment status once terminal (non-transient, or attempts exhausted)
     */
    public record Failure(String outcome, Integer httpStatus, String code, boolean transientError, String terminalStatus,
                          int latencyMs) implements Result {}

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final String token;
    private final java.time.Duration readTimeout;

    public MlClient(SpendGuardProperties props, ObjectMapper mapper) {
        this.mapper = mapper;
        this.baseUrl = props.ml().baseUrl().replaceAll("/+$", "");
        this.token = props.ml().serviceToken();
        this.readTimeout = props.ml().readTimeout();
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(props.ml().connectTimeout()).build();
    }

    public Result score(String requestId, String correlationId, String modelVersion, String expectedSha256, String bundleJson) {
        long t0 = System.nanoTime();
        try {
            String body = "{\"requestId\":" + mapper.writeValueAsString(requestId) + ",\"modelVersion\":" + mapper.writeValueAsString(modelVersion)
                    + ",\"expectedSha256\":" + mapper.writeValueAsString(expectedSha256) + ",\"bundle\":" + bundleJson + "}";
            HttpResponse<byte[]> res = http.send(request("/v1/score", correlationId, body, readTimeout), HttpResponse.BodyHandlers.ofByteArray());
            int ms = (int) ((System.nanoTime() - t0) / 1_000_000);
            if (res.statusCode() == 200) {
                try {
                    return new Success(mapper.readTree(res.body()), 200, ms);
                } catch (IOException e) {
                    return new Failure("ERROR", 200, "ML_INVALID_RESPONSE", false, "FAILED", ms);
                }
            }
            return classify(res.statusCode(), errorCode(res.body()), ms);
        } catch (HttpTimeoutException e) { // HttpConnectTimeoutException is a subclass
            return new Failure("TIMEOUT", null, "TIMEOUT", true, "UNAVAILABLE", elapsed(t0));
        } catch (IOException e) {
            return new Failure("ERROR", null, "ML_UNREACHABLE", true, "UNAVAILABLE", elapsed(t0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Failure("ERROR", null, "ML_UNREACHABLE", true, "UNAVAILABLE", elapsed(t0));
        }
    }

    /** The authoritative mapping of 08 section 5.3.1. */
    static Failure classify(int status, String code, int ms) {
        String c = code == null ? "HTTP_" + status : code;
        return switch (status) {
            case 422 -> "INSUFFICIENT_HISTORY".equals(c) ? new Failure("REJECTED", status, c, false, "UNAVAILABLE", ms)
                    : new Failure("REJECTED", status, "INVALID_BUNDLE", false, "FAILED", ms);
            case 404, 409 -> new Failure("BAD_ARTIFACT", status, c, false, "UNAVAILABLE", ms);
            case 401, 403 -> new Failure("ERROR", status, "UNAUTHORIZED", false, "UNAVAILABLE", ms);
            case 503 -> "OVERLOADED".equals(c) ? new Failure("UNAVAILABLE", status, c, true, "UNAVAILABLE", ms)
                    : new Failure("BAD_ARTIFACT", status, "MODEL_LOAD_FAILED".equals(c) ? c : "MODEL_LOAD_FAILED", false, "UNAVAILABLE", ms);
            case 500 -> new Failure("ERROR", status, "INTERNAL_ERROR", true, "FAILED", ms);
            default -> status >= 500 ? new Failure("ERROR", status, c, true, "UNAVAILABLE", ms)
                    : new Failure("ERROR", status, c, false, "FAILED", ms);
        };
    }

    /** Re-validation of a 200 (03 section 10, 08 section 6.2 step 5). @return null when usable, else the error code. */
    public static String validate(JsonNode r, String pinnedVersion, BigDecimal registryThreshold) {
        if (!r.path("score").isNumber() || !r.path("threshold").isNumber() || !r.path("riskLevel").isTextual()) {
            return "ML_INVALID_RESPONSE";
        }
        double score = r.get("score").asDouble();
        double thr = r.get("threshold").asDouble();
        if (!Double.isFinite(score) || score < 0 || score > 1 || !r.path("features").isObject() || r.get("features").isEmpty()
                || !r.path("qualifiers").isArray() || !r.path("signals").isArray()) {
            return "ML_INVALID_RESPONSE";
        }
        if (!pinnedVersion.equals(r.path("modelVersion").asText())
                || Math.abs(thr - registryThreshold.doubleValue()) > 1e-6
                || !r.get("riskLevel").asText().equals(score >= thr ? "ELEVATED" : "LOW")) {
            return "MODEL_MISMATCH";
        }
        return null;
    }

    @Override
    public void verify(String version, String expectedSha256) {
        try {
            String body = "{\"expectedSha256\":" + mapper.writeValueAsString(expectedSha256) + "}";
            HttpResponse<byte[]> res = http.send(request("/v1/models/" + version + "/verify", null, body, readTimeout.multipliedBy(3)),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200) {
                String code = errorCode(res.body());
                throw new VerificationFailed(code == null ? "HTTP_" + res.statusCode() : code);
            }
        } catch (HttpTimeoutException e) {
            throw new VerificationFailed("TIMEOUT");
        } catch (IOException e) {
            throw new VerificationFailed("ML_UNREACHABLE");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VerificationFailed("ML_UNREACHABLE");
        }
    }

    private HttpRequest request(String path, String correlationId, String body, java.time.Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (token != null && !token.isBlank()) {
            b.header("Authorization", "Bearer " + token);
        }
        if (correlationId != null) {
            b.header("X-Correlation-Id", correlationId);
        }
        return b.build();
    }

    private String errorCode(byte[] body) {
        try {
            JsonNode n = mapper.readTree(body);
            return n.hasNonNull("code") ? n.get("code").asText() : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static int elapsed(long t0) {
        return (int) ((System.nanoTime() - t0) / 1_000_000);
    }
}
