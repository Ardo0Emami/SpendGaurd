package ai.spendguard.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * One simulated browser against a running Core API (real HTTP, real session cookie, real CSRF cookie-to-header). Holds its own
 * cookie jar, so two instances are two independent sessions. Mutating calls echo the XSRF-TOKEN cookie as X-XSRF-TOKEN exactly
 * like the SPA; use the {@code *Raw} variants to control or omit the header.
 *
 * <pre>
 * ApiClient c = fx.login(user);                       // logged in, cookies set
 * c.get("/api/v1/me").status();                       // 200
 * c.post("/api/v1/tenants/" + t + "/invitations", Map.of(...)).json("invitation", "token");
 * </pre>
 */
public final class ApiClient {

    /** Status, headers, raw body and parsed JSON (null for empty bodies) of one response. */
    public record Response(int status, Map<String, List<String>> headers, String raw, JsonNode json) {
        public String code() {
            return json == null || json.get("code") == null ? null : json.get("code").asText();
        }

        /** Navigates the JSON body: {@code json("initialAdmin", "invitation", "token")}. */
        public String json(String... path) {
            JsonNode n = json;
            for (String p : path) {
                n = n == null ? null : n.get(p);
            }
            return n == null || n.isNull() ? null : n.asText();
        }

        public JsonNode node(String... path) {
            JsonNode n = json;
            for (String p : path) {
                n = n == null ? null : n.get(p);
            }
            return n;
        }

        public String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name)).findFirst()
                    .map(e -> e.getValue().get(0)).orElse(null);
        }
    }

    public static final String SESSION_COOKIE = "SG_SESSION";
    public static final String CSRF_COOKIE = "XSRF-TOKEN";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();

    private final String baseUrl;
    private final Map<String, String> cookies = new LinkedHashMap<>();

    public ApiClient(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String cookie(String name) {
        return cookies.get(name);
    }

    public void setCookie(String name, String value) {
        cookies.put(name, value);
    }

    /** A second browser holding the same cookies (e.g. a stolen session cookie, or "another tab"). */
    public ApiClient copy() {
        ApiClient c = new ApiClient(baseUrl);
        c.cookies.putAll(cookies);
        return c;
    }

    // -------------------------------------------------------------------------------------------- SPA-like calls

    public Response get(String path) {
        return send("GET", path, null, true, null);
    }

    public Response post(String path, Object body) {
        return send("POST", path, body, true, null);
    }

    public Response put(String path, Object body) {
        return send("PUT", path, body, true, null);
    }

    public Response patch(String path, Object body) {
        return send("PATCH", path, body, true, null);
    }

    public Response delete(String path) {
        return send("DELETE", path, null, true, null);
    }

    /** Primes the XSRF-TOKEN cookie like the SPA does before login. */
    public Response csrf() {
        return get("/api/v1/auth/csrf");
    }

    public Response login(String email, String password) {
        csrf();
        return post("/api/v1/auth/login", Map.of("email", email, "password", password));
    }

    // -------------------------------------------------------------------------------------------- raw control

    /** Mutating call without any CSRF header. */
    public Response postNoCsrf(String path, Object body) {
        return send("POST", path, body, false, null);
    }

    /** Mutating call with an explicit (possibly wrong) CSRF header value. */
    public Response postWithCsrf(String path, Object body, String csrfToken) {
        return send("POST", path, body, false, csrfToken);
    }

    /** Mutating call with extra request headers (e.g. Idempotency-Key). */
    public Response postWithHeaders(String path, Object body, Map<String, String> headers) {
        return send("POST", path, body, true, null, headers);
    }

    public Response send(String method, String path, Object body, boolean echoCsrf, String csrfOverride) {
        return send(method, path, body, echoCsrf, csrfOverride, Map.of());
    }

    public Response send(String method, String path, Object body, boolean echoCsrf, String csrfOverride, Map<String, String> extraHeaders) {
        try {
            HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body instanceof String s ? s : MAPPER.writeValueAsString(body));
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(60))
                    .header("Accept", "application/json, application/problem+json").method(method, publisher);
            if (body != null) {
                b.header("Content-Type", "application/json");
            }
            extraHeaders.forEach(b::header);
            if (!cookies.isEmpty()) {
                b.header("Cookie", cookies.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; ")));
            }
            boolean safe = method.equals("GET") || method.equals("HEAD");
            if (!safe && csrfOverride != null) {
                b.header("X-XSRF-TOKEN", csrfOverride);
            } else if (!safe && echoCsrf && cookies.containsKey(CSRF_COOKIE)) {
                b.header("X-XSRF-TOKEN", cookies.get(CSRF_COOKIE));
            }
            HttpResponse<String> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            res.headers().allValues("Set-Cookie").forEach(this::absorb); // in order: a later header wins
            String raw = res.body();
            JsonNode json = raw == null || raw.isBlank() ? null : MAPPER.readTree(raw);
            return new Response(res.statusCode(), res.headers().map(), raw, json);
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException("request failed: " + method + " " + path, e);
        }
    }

    private void absorb(String setCookie) {
        String[] parts = setCookie.split(";");
        int eq = parts[0].indexOf('=');
        String name = parts[0].substring(0, eq).trim();
        String value = parts[0].substring(eq + 1).trim();
        // judge the attributes only: a random token value can contain "1970" (that made cookies vanish ~1 in 2000, i.e. the CSRF 403 flake)
        boolean expired = value.isEmpty();
        for (int i = 1; i < parts.length; i++) {
            String attr = parts[i].trim().toLowerCase();
            expired |= attr.equals("max-age=0") || (attr.startsWith("expires=") && attr.contains("1970"));
        }
        if (expired) {
            cookies.remove(name);
        } else {
            cookies.put(name, value);
        }
    }
}
