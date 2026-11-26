package ai.spendguard.explanation.provider;

import java.time.Duration;

/** Provider port (09 section 5.1). The domain depends only on this interface. */
public interface ExplanationProvider {

    /** "claude" | "fake" | "disabled". */
    String id();

    /** The model id used in the cache key (configured model for claude, fixed for fake, null for disabled). */
    String configuredModel();

    ProviderResult generate(ProviderRequest request) throws ProviderException;

    record ProviderRequest(String systemPrompt, String userMessage, String toolSchemaJson, int maxTokens, double temperature, Duration deadline) {}

    /** {@code toolInputJson} is null when the model made no tool call. */
    record ProviderResult(String toolInputJson, String modelId, String stopReason, int inputTokens, int outputTokens, long latencyMs, int attempts) {}

    /** Typed failure; {@code reason} is the wire reason code of 09 section 6.2. */
    class ProviderException extends Exception {
        private final String reason;
        private final int attempts;

        public ProviderException(String reason, String message, int attempts) {
            super(message);
            this.reason = reason;
            this.attempts = attempts;
        }

        public String reason() { return reason; }

        public int attempts() { return attempts; }

        public static ProviderException disabled() { return new ProviderException("PROVIDER_DISABLED", "provider disabled", 0); }

        public static ProviderException missingCredentials() { return new ProviderException("MISSING_CREDENTIALS", "no API key", 0); }

        public static ProviderException timeout(int attempts) { return new ProviderException("PROVIDER_TIMEOUT", "timeout", attempts); }

        public static ProviderException rateLimited(int attempts) { return new ProviderException("PROVIDER_RATE_LIMITED", "rate limited", attempts); }

        public static ProviderException unavailable(int attempts) { return new ProviderException("PROVIDER_ERROR", "provider error", attempts); }

        public static ProviderException invalid(int attempts) { return new ProviderException("PROVIDER_INVALID_RESPONSE", "invalid response", attempts); }
    }
}
