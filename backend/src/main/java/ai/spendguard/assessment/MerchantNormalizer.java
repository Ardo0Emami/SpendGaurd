package ai.spendguard.assessment;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;

/** Doc/06 section 11.2, normalization_version 1: NFKC, case folding approximation, whitespace/control collapse, trim. */
public final class MerchantNormalizer {

    public static final int VERSION = 1;
    private static final int MAX = 400;

    private MerchantNormalizer() {}

    /** Empty when the input normalizes to nothing or is longer than 400 characters (MERCHANT_INVALID). */
    public static Optional<String> normalize(String merchant) {
        if (merchant == null) {
            return Optional.empty();
        }
        String s = Normalizer.normalize(merchant, Normalizer.Form.NFKC);
        s = s.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
        s = Normalizer.normalize(s, Normalizer.Form.NFKC);
        s = s.replaceAll("[\\p{javaWhitespace}\\p{Cc}\\p{Cf}\\p{Z}]+", " ").strip();
        return s.isEmpty() || s.length() > MAX ? Optional.empty() : Optional.of(s);
    }
}
