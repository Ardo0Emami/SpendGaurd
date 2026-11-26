package ai.spendguard.assessment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** AC-05.3: Doc/06 section 11.2 test vectors. */
class MerchantNormalizerTest {

    @Test
    void vectors() {
        assertThat(MerchantNormalizer.normalize("  Hilton   Toronto ")).contains("hilton toronto");
        assertThat(MerchantNormalizer.normalize("HILTON TORONTO")).contains("hilton toronto");
        assertThat(MerchantNormalizer.normalize("ＨＩＬＴＯＮ Toronto")).contains("hilton toronto");
        assertThat(MerchantNormalizer.normalize("Straße Café")).isEqualTo(MerchantNormalizer.normalize("Strasse Café"));
        assertThat(MerchantNormalizer.normalize("a \tb")).contains("a b");
        assertThat(MerchantNormalizer.normalize("   ")).isEmpty();
        assertThat(MerchantNormalizer.normalize("x".repeat(401))).isEmpty();
    }
}
