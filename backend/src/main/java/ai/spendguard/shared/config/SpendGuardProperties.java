package ai.spendguard.shared.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** {@code spendguard.*} (03 section 16 / 16.1). Invalid values fail startup. */
@Validated
@ConfigurationProperties("spendguard")
public record SpendGuardProperties(
        @Valid @DefaultValue Session session,
        @Valid @DefaultValue Security security,
        @Valid @DefaultValue Idempotency idempotency,
        @Valid @DefaultValue Outbox outbox,
        @Valid @DefaultValue Ml ml,
        @Valid @DefaultValue Llm llm,
        @Valid @DefaultValue Explanation explanation,
        @Valid @DefaultValue Db db,
        @Valid @DefaultValue Monitoring monitoring,
        @Valid @DefaultValue Audit audit,
        @Valid @DefaultValue Clock clock,
        @Valid @DefaultValue Bootstrap bootstrap) {

    public record Session(@DefaultValue("PT30M") @NotNull Duration idleTimeout,
                          @DefaultValue("PT8H") @NotNull Duration absoluteTimeout) {}

    /** Argon2id parameters (05 section 3.2) and the hashing concurrency guard. */
    public record Security(@DefaultValue("5") @Min(1) int loginMaxFailures,
                           @DefaultValue("PT15M") @NotNull Duration loginLockWindow,
                           @DefaultValue("20") @Min(1) int ipMaxFailures,
                           @DefaultValue("65536") @Min(8) int argon2MemoryKib,
                           @DefaultValue("3") @Min(1) int argon2Iterations,
                           @DefaultValue("1") @Min(1) int argon2Parallelism,
                           @DefaultValue("4") @Min(1) int maxConcurrentHashes,
                           @DefaultValue("PT5S") @NotNull Duration hashWait) {}

    /** First platform administrator (05 section 3.8): operator-supplied email and SHA-256 of the setup token. Blank = endpoint closed. */
    public record Bootstrap(String email, String tokenSha256) {}

    public record Idempotency(@DefaultValue("PT24H") @NotNull Duration retention) {}

    public record Outbox(@DefaultValue("true") boolean enabled,
                         @DefaultValue("PT2S") @NotNull Duration pollInterval,
                         @DefaultValue("10") @Min(1) int batchSize,
                         @DefaultValue("4") @Min(1) int threads,
                         @DefaultValue("5") @Min(1) int maxAttempts,
                         @DefaultValue("PT5S") @NotNull Duration backoffBase,
                         @DefaultValue("PT5M") @NotNull Duration backoffCap,
                         @DefaultValue("PT60S") @NotNull Duration lease,
                         @DefaultValue("PT30S") @NotNull Duration reaperInterval) {}

    public record Ml(@DefaultValue("http://ml:8000") @NotNull String baseUrl,
                     @DefaultValue("PT2S") @NotNull Duration connectTimeout,
                     @DefaultValue("PT10S") @NotNull Duration readTimeout,
                     String serviceToken,
                     @DefaultValue("180") @Min(1) int historyDays,
                     @DefaultValue("500") @Min(1) int historyMaxRows,
                     @DefaultValue("1000") @Min(1) int peerMaxRows) {}

    public record Llm(@DefaultValue("fake") @NotNull String provider,
                      @DefaultValue("PT12S") @NotNull Duration attemptTimeout,
                      @DefaultValue("PT28S") @NotNull Duration providerBudget,
                      @DefaultValue("2") @Min(1) int maxAttempts,
                      @DefaultValue("PT1S") @NotNull Duration backoff,
                      @DefaultValue("v1") @NotNull String promptVersion,
                      @DefaultValue("10") @Min(1) int requestsPerMinute,
                      String model,
                      String apiKey) {}

    public record Explanation(@DefaultValue("PT35S") @NotNull Duration deadline) {}

    public record Db(@DefaultValue("PT10S") @NotNull Duration queryTimeout) {}

    public record Monitoring(@DefaultValue("200") @Min(1) int minReferenceRows) {}

    public record Audit(@DefaultValue("true") boolean redactionEnabled) {}

    public record Clock(@DefaultValue("UTC") @NotNull String zone) {}

    /** Ordering rules of 03 section 16.1 that can be checked inside the core API. Throws on violation (fail fast). */
    public void validateTimeouts() {
        Duration neededByProvider = llm.attemptTimeout().multipliedBy(llm.maxAttempts())
                .plus(llm.backoff().multipliedBy(llm.maxAttempts() - 1L));
        if (llm.providerBudget().compareTo(neededByProvider) < 0) {
            throw new IllegalStateException("spendguard.llm.provider-budget must cover all attempts and backoff ("
                    + neededByProvider + ")");
        }
        if (explanation.deadline().compareTo(llm.providerBudget()) <= 0) {
            throw new IllegalStateException("spendguard.explanation.deadline must exceed spendguard.llm.provider-budget");
        }
        if (outbox.lease().compareTo(ml.readTimeout().multipliedBy(2)) <= 0) {
            throw new IllegalStateException("spendguard.outbox.lease must exceed 2 x spendguard.ml.read-timeout");
        }
        if (outbox.backoffCap().compareTo(outbox.backoffBase()) < 0) {
            throw new IllegalStateException("spendguard.outbox.backoff-cap must be >= backoff-base");
        }
    }
}
