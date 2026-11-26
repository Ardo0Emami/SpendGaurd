package ai.spendguard.shared.db;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.UUID;

/** Helpers for hand-written row mappers (UUID and DATETIME2 columns, ROWVERSION as an opaque string). */
public final class Rows {

    private Rows() {}

    public static UUID uuid(ResultSet rs, String col) throws SQLException {
        String s = rs.getString(col);
        return s == null ? null : UUID.fromString(s);
    }

    public static LocalDateTime ts(ResultSet rs, String col) throws SQLException {
        return rs.getObject(col, LocalDateTime.class);
    }

    public static String rowVersion(ResultSet rs, String col) throws SQLException {
        byte[] b = rs.getBytes(col);
        return b == null ? null : Base64.getEncoder().encodeToString(b);
    }

    /** Null for a value that is not valid base64 (callers answer STALE_VERSION / validation). */
    public static byte[] decodeRowVersion(String v) {
        try {
            return Base64.getDecoder().decode(v);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
