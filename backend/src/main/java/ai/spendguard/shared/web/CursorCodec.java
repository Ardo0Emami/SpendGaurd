package ai.spendguard.shared.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Opaque, HMAC-signed cursors for append-only lists (10 section 1.4). The key is ephemeral (per process): a cursor from before
 * a restart is rejected with 400 INVALID_CURSOR, as the contract allows. The payload is the monotonic audit sequence number.
 */
@Component
public class CursorCodec {

    private final byte[] key = new byte[32];

    public CursorCodec() {
        new SecureRandom().nextBytes(key);
    }

    public String encode(long position) {
        String payload = Long.toString(position);
        return b64(payload.getBytes(StandardCharsets.UTF_8)) + "." + b64(mac(payload));
    }

    /** Null cursor means the first page. */
    public Long decode(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        String[] parts = cursor.split("\\.");
        try {
            if (parts.length != 2) {
                throw new IllegalArgumentException();
            }
            String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(mac(payload), Base64.getUrlDecoder().decode(parts[1]))) {
                throw new IllegalArgumentException();
            }
            return Long.parseLong(payload);
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.INVALID_CURSOR, "The cursor is invalid.");
        }
    }

    private byte[] mac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
