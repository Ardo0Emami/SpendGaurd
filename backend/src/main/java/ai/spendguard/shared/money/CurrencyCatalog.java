package ai.spendguard.shared.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reads the immutable {@code currency} reference table (migrations only); lookups are cached for the process lifetime. */
@Component
public class CurrencyCatalog {

    public record Entry(String code, int minorUnits, boolean supported) {}

    private final JdbcClient jdbc;
    private final ConcurrentHashMap<String, Optional<Entry>> cache = new ConcurrentHashMap<>();

    public CurrencyCatalog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Entry> find(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return cache.computeIfAbsent(code, c -> jdbc.sql("SELECT code, minor_units, is_supported FROM currency WHERE code = :c")
                .param("c", c).query((rs, i) -> new Entry(rs.getString(1).trim(), rs.getInt(2), rs.getBoolean(3))).optional());
    }

    /** Wire money amount at the currency's full scale ("350.00"); an unknown currency keeps the stored scale-4 value. */
    public String format(BigDecimal amount, String currency) {
        if (amount == null) {
            return null;
        }
        return find(currency).map(e -> amount.setScale(e.minorUnits(), RoundingMode.UNNECESSARY)).orElse(amount).toPlainString();
    }
}
