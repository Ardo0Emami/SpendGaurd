package ai.spendguard.shared.time;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Wire timestamps: ISO-8601 UTC with millisecond precision (10 section 1.1). Database values are UTC DATETIME2(3). */
public final class Wire {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private Wire() {}

    public static String ts(LocalDateTime utc) {
        return utc == null ? null : FMT.format(utc.atZone(ZoneOffset.UTC));
    }

    public static LocalDateTime utc(java.time.Clock clock) {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
