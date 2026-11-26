package ai.spendguard.explanation.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.TreeMap;

/** Untrusted-text transformation (09 section 3.4, C3) and canonical JSON hashing (3.5). */
public final class Text {

    private Text() {}

    /** C3 steps 1-2 plus whitespace collapse (3.1): control, zero-width and bidi characters removed, NFKC, one line. */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replaceAll("[\\p{Cc}&&[^\\n\\t]]|\\p{Cf}", "");
        s = Normalizer.normalize(s, Normalizer.Form.NFKC);
        return s.replaceAll("(?U)\\s+", " ").trim();
    }

    /** C3 step 3: {@code &} first, then {@code <} and {@code >}. */
    public static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Reverse of {@link #escape} for plain-text rendering (never used for the prompt). */
    public static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
    }

    public record Cut(String text, boolean truncated) {}

    /** Normalize, escape, then truncate the escaped value to {@code max}, never splitting an entity or a surrogate pair (C3 step 4). */
    public static Cut untrusted(String raw, int max) {
        String escaped = escape(normalize(raw));
        if (escaped.length() <= max) {
            return new Cut(escaped, false);
        }
        int end = max;
        int amp = escaped.lastIndexOf('&', end - 1);
        if (amp >= 0 && escaped.indexOf(';', amp) >= end) { // an entity starting before the cut would be split
            end = amp;
        }
        if (end > 0 && Character.isHighSurrogate(escaped.charAt(end - 1))) {
            end--;
        }
        return new Cut(escaped.substring(0, end), true);
    }

    /** RFC 8785 style canonical JSON of the snapshot subset used here: sorted keys, no whitespace, strings/booleans/integers. */
    public static String canonical(JsonNode n) {
        StringBuilder sb = new StringBuilder();
        write(n, sb);
        return sb.toString();
    }

    private static void write(JsonNode n, StringBuilder sb) {
        if (n.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            for (Iterator<java.util.Map.Entry<String, JsonNode>> it = n.fields(); it.hasNext(); ) {
                var e = it.next();
                sorted.put(e.getKey(), e.getValue());
            }
            sb.append('{');
            boolean first = true;
            for (var e : sorted.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(new com.fasterxml.jackson.databind.node.TextNode(e.getKey()));
                sb.append(':');
                write(e.getValue(), sb);
            }
            sb.append('}');
        } else if (n.isArray()) {
            sb.append('[');
            for (int i = 0; i < n.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                write(n.get(i), sb);
            }
            sb.append(']');
        } else {
            sb.append(n.toString()); // quoted JSON string / true / false / null / integer
        }
    }

    public static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
