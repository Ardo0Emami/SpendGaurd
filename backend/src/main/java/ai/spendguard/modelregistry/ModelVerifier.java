package ai.spendguard.modelregistry;

/** Port to the ML service's {@code POST /v1/models/{version}/verify} (08 section 5.2); implemented by assessment.ml's client. */
public interface ModelVerifier {

    /** Loads, hash-verifies and smoke-scores the artifact. Throws {@link VerificationFailed} on any failure (service error code in the message). */
    void verify(String version, String expectedSha256);

    class VerificationFailed extends RuntimeException {
        public VerificationFailed(String message) {
            super(message);
        }
    }
}
