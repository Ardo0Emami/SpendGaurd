package ai.spendguard.identity.auth;

import ai.spendguard.shared.web.ApiException.FieldError;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** NIST SP 800-63B style policy (05 section 3.3): length 12-128, no composition rules, blocklist and context words. */
public final class PasswordPolicy {

    public static final int MIN = 12;
    public static final int MAX = 128;

    /** shortcut: a short bundled list of the most common breached passwords of at least 12 characters; swap for a full list file when needed. */
    private static final Set<String> COMMON = Set.of(
            "password1234", "password12345", "passwordpassword", "password123456", "123456789012", "1234567890123", "123456789abc",
            "qwertyuiop12", "qwertyuiopas", "qwerty123456", "qwertyuiop123", "1q2w3e4r5t6y", "iloveyou1234", "iloveyou12345",
            "letmein12345", "letmein123456", "welcome12345", "welcome123456", "administrator", "administrator1", "changeme1234",
            "changeme12345", "abcdefghijkl", "abcd1234abcd", "000000000000", "111111111111", "aaaaaaaaaaaa", "trustno1trustno1",
            "monkey123456", "dragon123456", "football1234", "baseball1234", "superman1234", "sunshine1234", "princess1234",
            "passw0rd1234", "p@ssw0rd1234", "p@ssword1234", "admin1234567", "root12345678", "test12345678", "testtesttest");

    private PasswordPolicy() {}

    /**
     * @param field          request field the errors refer to
     * @param context        lower-case words the password must not contain (email local part, display name, tenant slug)
     */
    public static List<FieldError> check(String password, String field, List<String> context) {
        List<FieldError> errors = new ArrayList<>();
        if (password == null || password.isEmpty()) {
            errors.add(new FieldError(field, "REQUIRED", "Password is required."));
            return errors;
        }
        String n = Normalizer.normalize(password, Normalizer.Form.NFKC);
        if (n.codePointCount(0, n.length()) < MIN) {
            errors.add(new FieldError(field, "TOO_SHORT", "Password must be at least " + MIN + " characters."));
        } else if (n.codePointCount(0, n.length()) > MAX) {
            errors.add(new FieldError(field, "TOO_LONG", "Password must be at most " + MAX + " characters."));
        }
        String lower = n.toLowerCase(Locale.ROOT);
        boolean weak = COMMON.contains(lower) || lower.contains("spendguard");
        for (String c : context) {
            if (c != null && c.length() >= 3 && lower.contains(c.toLowerCase(Locale.ROOT))) {
                weak = true;
            }
        }
        if (weak) {
            errors.add(new FieldError(field, "WEAK_PASSWORD", "Password is too common or contains your name, email or organisation."));
        }
        return errors;
    }
}
