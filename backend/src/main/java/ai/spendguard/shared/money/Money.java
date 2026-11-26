package ai.spendguard.shared.money;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import java.math.BigDecimal;
import java.util.Objects;

/** Exact money: {@link BigDecimal} in the currency's scale, JSON string amount (never a float). */
public record Money(@JsonSerialize(using = ToStringSerializer.class) BigDecimal amount, Currency currency)
        implements Comparable<Money> {

    public Money {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        if (amount.scale() > currency.minorUnits() && amount.stripTrailingZeros().scale() > currency.minorUnits()) {
            throw new IllegalArgumentException(
                    currency.code() + " allows at most " + currency.minorUnits() + " decimal places: " + amount.toPlainString());
        }
        amount = amount.setScale(currency.minorUnits());
    }

    public static Money of(String amount, Currency currency) {
        return new Money(new BigDecimal(amount), currency);
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(amount.add(other.amount), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(amount.subtract(other.amount), currency);
    }

    public boolean isPositive() {
        return amount.signum() > 0;
    }

    @Override
    public int compareTo(Money other) {
        requireSameCurrency(other);
        return amount.compareTo(other.amount);
    }

    private void requireSameCurrency(Money other) {
        if (!currency.equals(other.currency)) {
            throw new IllegalArgumentException("currency mismatch: " + currency.code() + " vs " + other.currency.code());
        }
    }
}
