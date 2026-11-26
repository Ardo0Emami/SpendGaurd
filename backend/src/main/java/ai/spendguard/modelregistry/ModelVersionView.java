package ai.spendguard.modelregistry;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/** A registered model version. {@code metadataJson} is the verbatim metadata.json (carries the drift reference distribution). */
public record ModelVersionView(UUID id, String version, String algorithm, String sha256, String artifactUri,
                               String featureSchemaVersion, BigDecimal threshold, String status, String metadataJson,
                               LocalDateTime registeredAt, LocalDateTime activatedAt, LocalDateTime retiredAt) {
}
