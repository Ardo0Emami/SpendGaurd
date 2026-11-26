package ai.spendguard.explanation.provider;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Anthropic adapter (09 section 5.2). The attempt/backoff/budget policy lives here and is unit-tested against a fake
 * {@link ClaudeTransport}; the real transport ({@link SdkClaudeTransport}) wraps the official Anthropic Java SDK with its own retries
 * disabled. Never logs prompt, snapshot or output text, and never the API key.
 */
public class ClaudeExplanationProvider implements ExplanationProvider {

    private static final Logger LOG = LoggerFactory.getLogger(ClaudeExplanationProvider.class);

    /** One HTTP attempt. */
    public interface ClaudeTransport {
        boolean hasCredentials();

        RawResponse send(ProviderRequest request, Duration attemptTimeout) throws TransportException;
    }

    public record RawResponse(String toolInputJson, String modelId, String stopReason, int inputTokens, int outputTokens, String requestId) {}

    /** {@code status} is the HTTP status, or 0 for connection errors and -1 for a client-side timeout. */
    public static class TransportException extends Exception {
        private final int status;
        private final Duration retryAfter;

        public TransportException(int status, Duration retryAfter) {
            super("transport status " + status);
            this.status = status;
            this.retryAfter = retryAfter;
        }

        public int status() { return status; }

        public Duration retryAfter() { return retryAfter; }
    }

    public interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private final String model;
    private final ClaudeTransport transport;
    private final Duration attemptTimeout;
    private final Duration providerBudget;
    private final int maxAttempts;
    private final Duration backoff;
    private final Clock clock;
    private final Sleeper sleeper;
    private final DoubleSupplier jitter; // 0..1

    public ClaudeExplanationProvider(String model, ClaudeTransport transport, Duration attemptTimeout, Duration providerBudget, int maxAttempts,
                                     Duration backoff, Clock clock, Sleeper sleeper, DoubleSupplier jitter) {
        this.model = model;
        this.transport = transport;
        this.attemptTimeout = attemptTimeout;
        this.providerBudget = providerBudget;
        this.maxAttempts = maxAttempts;
        this.backoff = backoff;
        this.clock = clock;
        this.sleeper = sleeper;
        this.jitter = jitter;
    }

    public static ClaudeExplanationProvider create(String model, ClaudeTransport transport, Duration attemptTimeout, Duration budget,
                                                   int maxAttempts, Duration backoff, Clock clock) {
        return new ClaudeExplanationProvider(model, transport, attemptTimeout, budget, maxAttempts, backoff, clock,
                d -> Thread.sleep(d.toMillis()), () -> ThreadLocalRandom.current().nextDouble());
    }

    @Override
    public String id() { return "claude"; }

    @Override
    public String configuredModel() { return model; }

    @Override
    public ProviderResult generate(ProviderRequest request) throws ProviderException {
        if (!transport.hasCredentials()) {
            throw ProviderException.missingCredentials();
        }
        long start = clock.millis();
        int attempt = 0;
        while (true) {
            attempt++;
            Duration remaining = providerBudget.minus(Duration.ofMillis(clock.millis() - start));
            Duration timeout = remaining.compareTo(attemptTimeout) < 0 ? remaining : attemptTimeout;
            if (timeout.isNegative() || timeout.isZero()) {
                throw ProviderException.timeout(attempt - 1);
            }
            try {
                RawResponse r = transport.send(request, timeout);
                long latency = clock.millis() - start;
                LOG.info("llm call ok requestId={} model={} stopReason={} inputTokens={} outputTokens={} latencyMs={} attempts={}",
                        r.requestId(), r.modelId(), r.stopReason(), r.inputTokens(), r.outputTokens(), latency, attempt);
                return new ProviderResult(r.toolInputJson(), r.modelId(), r.stopReason(), r.inputTokens(), r.outputTokens(), latency, attempt);
            } catch (TransportException e) {
                int st = e.status();
                if (st == 401) {
                    throw new ProviderException("MISSING_CREDENTIALS", "authentication rejected", attempt);
                }
                if (st == 400) {
                    throw ProviderException.invalid(attempt);
                }
                boolean retryable = st == 429 || st >= 500 || st == 0 || st == -1;
                if (!retryable) {
                    throw ProviderException.unavailable(attempt);
                }
                Duration wait = waitFor(e);
                Duration left = providerBudget.minus(Duration.ofMillis(clock.millis() - start));
                if (attempt >= maxAttempts || wait.compareTo(left) >= 0) {
                    LOG.warn("llm call failed status={} attempts={}", st, attempt);
                    throw st == 429 ? ProviderException.rateLimited(attempt) : st == -1 ? ProviderException.timeout(attempt)
                            : ProviderException.unavailable(attempt);
                }
                try {
                    sleeper.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw ProviderException.unavailable(attempt);
                }
            }
        }
    }

    /** Backoff with +-25 % jitter; Retry-After is honoured only when it fits the remaining budget (checked by the caller). */
    private Duration waitFor(TransportException e) {
        if (e.retryAfter() != null) {
            return e.retryAfter();
        }
        double factor = 0.75 + 0.5 * jitter.getAsDouble();
        return Duration.ofMillis((long) (backoff.toMillis() * factor));
    }
}
