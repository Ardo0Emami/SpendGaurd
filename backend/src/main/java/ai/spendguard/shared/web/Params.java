package ai.spendguard.shared.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Query-parameter handling of 10 section 1.4: unknown parameters are rejected, page sizes clamped, sorts allow-listed. */
public final class Params {

    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_CURSOR_LIMIT = 200;

    private Params() {}

    /** 400 UNKNOWN_PARAMETER for any query parameter outside the endpoint's list (catches typos that would widen a filter). */
    public static void allowOnly(HttpServletRequest req, String... allowed) {
        Set<String> ok = Set.of(allowed);
        for (String name : Collections.list(req.getParameterNames())) {
            if (!ok.contains(name)) {
                throw new ApiException(ErrorCode.UNKNOWN_PARAMETER, "Unknown query parameter: " + sanitize(name));
            }
        }
    }

    private static String sanitize(String s) {
        return s.length() > 40 ? s.substring(0, 40).replaceAll("[^A-Za-z0-9_.-]", "_") : s.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    public static int page(Integer page) {
        return page == null || page < 0 ? 0 : page;
    }

    /** Default 20, clamped to 100. */
    public static int size(Integer size) {
        return size == null || size < 1 ? 20 : Math.min(size, MAX_PAGE_SIZE);
    }

    /** Default 50, clamped to 200. */
    public static int limit(Integer limit, int def) {
        return limit == null || limit < 1 ? def : Math.min(limit, MAX_CURSOR_LIMIT);
    }

    /** Comma-separated enumeration; blank means no filter. */
    public static List<String> csv(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** A UUID filter that is malformed simply matches nothing (never a 400: no probing). */
    public static UUID uuidOrNull(String s) {
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** {@code field[,direction]} against an allow-list mapping wire names to SQL column expressions. */
    public static String orderBy(String sort, java.util.Map<String, String> allowed, String defaultOrder) {
        if (sort == null || sort.isBlank()) {
            return defaultOrder;
        }
        String[] parts = sort.split(",");
        String col = allowed.get(parts[0].trim());
        boolean dirOk = parts.length == 1 || parts.length == 2 && (parts[1].trim().equalsIgnoreCase("asc") || parts[1].trim().equalsIgnoreCase("desc"));
        if (col == null || !dirOk) {
            throw new ApiException(ErrorCode.INVALID_SORT, "Invalid sort field.");
        }
        return col + (parts.length == 2 && parts[1].trim().equalsIgnoreCase("desc") ? " DESC" : " ASC");
    }
}
