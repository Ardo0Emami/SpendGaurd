package ai.spendguard.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.spendguard.audit.internal.Redactor;
import ai.spendguard.shared.web.ApiException;
import ai.spendguard.shared.web.CursorCodec;
import ai.spendguard.shared.web.ErrorCode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 05 section 13 / 07 section 9.1: allow-list redaction, plus the signed cursor. */
class RedactorTest {

    private final Redactor redactor = new Redactor();

    @Test
    void onlyAllowListedKeysSurviveAndUnknownTypesKeepNothing() {
        Map<String, Object> in = Map.of("roles", List.of("EMPLOYEE"), "status", "ACTIVE", "password", "hunter2", "token", "abc",
                "passwordHash", "x", "email", "a@b.c", "sessionId", "s");
        assertThat(redactor.redact("MEMBERSHIP", in)).containsOnlyKeys("roles", "status");
        assertThat(redactor.redact("SOMETHING_ELSE", in)).isEmpty();
        assertThat(redactor.redact("MEMBERSHIP", Map.of("roles", Map.of("token", "t", "x", 1)))).containsEntry("roles", Map.of());
    }

    @Test
    void cursorsAreSignedAndTamperingIsRejected() {
        CursorCodec codec = new CursorCodec();
        String c = codec.encode(42);
        assertThat(codec.decode(c)).isEqualTo(42L);
        assertThat(codec.decode(null)).isNull();
        assertThatThrownBy(() -> codec.decode("x" + c)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_CURSOR));
        assertThatThrownBy(() -> new CursorCodec().decode(c)).isInstanceOf(ApiException.class); // another key: rejected
    }
}
