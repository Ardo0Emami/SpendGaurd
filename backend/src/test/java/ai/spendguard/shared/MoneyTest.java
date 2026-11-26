package ai.spendguard.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ai.spendguard.shared.money.Currency;
import ai.spendguard.shared.money.Money;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class MoneyTest {

    private static final Currency CAD = Currency.of("CAD", 2);
    private static final Currency JPY = Currency.of("JPY", 0);
    private static final Currency BHD = Currency.of("BHD", 3);

    @Test
    void boundaryAmountsAreExact() {
        Money limit = Money.of("350.00", CAD);
        assertThat(Money.of("350.01", CAD).compareTo(limit)).isPositive();
        assertThat(Money.of("350", CAD)).isEqualTo(limit);
        assertThat(Money.of("350.0000", CAD).amount().scale()).isEqualTo(2);
        assertThat(Money.of("349.99", CAD).minus(Money.of("0.01", CAD)).amount()).isEqualByComparingTo("349.98");
    }

    @Test
    void scaleAboveMinorUnitsIsRejected() {
        assertThatThrownBy(() -> Money.of("350.001", CAD)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.of("1.5", JPY)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Money.of("1.125", BHD).amount().toPlainString()).isEqualTo("1.125");
    }

    @Test
    void currenciesNeverMix() {
        assertThatThrownBy(() -> Money.of("1", CAD).plus(Money.of("1", JPY))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidCurrencyCodeRejected() {
        assertThatThrownBy(() -> Currency.of("cad", 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Currency.of("CAD", 5)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void amountSerializesAsJsonString() throws Exception {
        String json = new ObjectMapper().writeValueAsString(Money.of("120.5", CAD));
        assertThat(json).contains("\"amount\":\"120.50\"");
    }
}
