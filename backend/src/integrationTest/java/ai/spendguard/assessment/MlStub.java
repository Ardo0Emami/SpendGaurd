package ai.spendguard.assessment;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/** JDK HttpServer stand-in for the ML service: a per-test programmable handler plus a log of received requests. */
public final class MlStub {

    public record Req(String path, String authorization, String correlationId, String body) {}

    public record Resp(int status, String body, long delayMs) {
        public static Resp json(int status, String body) {
            return new Resp(status, body, 0);
        }

        public static Resp problem(int status, String code) {
            return new Resp(status, "{\"type\":\"about:blank\",\"title\":\"" + code + "\",\"status\":" + status + ",\"code\":\"" + code + "\"}", 0);
        }
    }

    private final HttpServer server;
    public final List<Req> requests = new CopyOnWriteArrayList<>();
    private volatile Function<Req, Resp> handler = r -> Resp.problem(500, "INTERNAL_ERROR");

    public MlStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void reset(Function<Req, Resp> h) {
        requests.clear();
        handler = h;
    }

    private void handle(HttpExchange ex) throws IOException {
        Req r = new Req(ex.getRequestURI().getPath(), ex.getRequestHeaders().getFirst("Authorization"),
                ex.getRequestHeaders().getFirst("X-Correlation-Id"), new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        requests.add(r);
        Resp resp = handler.apply(r);
        try {
            if (resp.delayMs() > 0) {
                Thread.sleep(resp.delayMs());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byte[] b = resp.body().getBytes(StandardCharsets.UTF_8);
        try {
            ex.getResponseHeaders().add("Content-Type", resp.status() == 200 ? "application/json" : "application/problem+json");
            ex.sendResponseHeaders(resp.status(), b.length);
            ex.getResponseBody().write(b);
        } catch (IOException ignored) { // client gave up (timeout test)
        } finally {
            ex.close();
        }
    }

    public static Resp problem(int status, String code) {
        return Resp.problem(status, code);
    }

    /** A valid score response echoing the request's model version. */
    public static Resp success(Req r, double score, double threshold) {
        String version = r.body().replaceAll("(?s).*\"modelVersion\":\"([^\"]+)\".*", "$1");
        String risk = score >= threshold ? "ELEVATED" : "LOW";
        return Resp.json(200, ("{\"requestId\":\"x\",\"modelVersion\":\"%s\",\"featureSchema\":\"fs-v1\",\"score\":%s,\"threshold\":%s,"
                + "\"riskLevel\":\"%s\",\"scoreSemantics\":\"CLASSIFIER_SCORE_UNCALIBRATED\",\"qualified\":false,\"qualifiers\":[],"
                + "\"features\":{\"log_amount\":6.5,\"amount_robust_z_peer\":1.2},\"signals\":[{\"group\":\"AMOUNT_VS_PEERS\","
                + "\"contribution\":0.3,\"direction\":\"RAISES_RISK\",\"observations\":{},\"inference\":\"high\"}],"
                + "\"evidenceHash\":\"%s\",\"serviceLatencyMs\":7}").formatted(version, score, threshold, risk, "0".repeat(64)));
    }
}
