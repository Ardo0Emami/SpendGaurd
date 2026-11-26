package ai.spendguard.shared.money;

import java.util.regex.Pattern;

/** ISO-4217 code plus its minor units (CAD 2, JPY 0, BHD 3). The {@code currency} table is the authority for supported codes. */
public record Currency(String code, int minorUnits) {

    private static final Pattern CODE = Pattern.compile("[A-Z]{3}");

    public Currency {
        if (code == null || !CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("currency code must be 3 upper-case letters: " + code);
        }
        if (minorUnits < 0 || minorUnits > 4) {
            throw new IllegalArgumentException("minorUnits must be 0..4: " + minorUnits);
        }
    }

    public static Currency of(String code, int minorUnits) {
        return new Currency(code, minorUnits);
    }
}
