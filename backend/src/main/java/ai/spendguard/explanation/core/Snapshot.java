package ai.spendguard.explanation.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The {@code snapshot-v1} evidence document with its canonical JSON and hash, plus id-based accessors (09 section 3). */
public final class Snapshot {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern POL_N = Pattern.compile("^POL-([1-9][0-9]*)$");
    private static final Pattern DUP_N = Pattern.compile("^DUP-([1-9][0-9]*)$");
    private static final Pattern ML_N = Pattern.compile("^ML-([2-9]|[1-9][0-9]+)$");
    static final List<String> SECTIONS = List.of("expense", "revision", "policy", "duplicate", "ml");

    private final ObjectNode json;
    private final String canonical;
    private final String hash;

    public Snapshot(ObjectNode json) {
        this.json = json;
        this.canonical = Text.canonical(json);
        this.hash = Text.sha256Hex(canonical);
    }

    public static Snapshot parse(String storedJson) {
        try {
            return new Snapshot((ObjectNode) MAPPER.readTree(storedJson));
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("stored snapshot is not valid JSON", e);
        }
    }

    public ObjectNode json() { return json; }

    public String canonicalJson() { return canonical; }

    /** Lower-case hex SHA-256 of the canonical JSON. */
    public String hash() { return hash; }

    /** The evidence node of an id such as {@code POL-1}, or null. */
    public JsonNode node(String ref) {
        for (String s : SECTIONS) {
            JsonNode sec = json.get(s);
            if (sec != null && sec.has(ref)) {
                return sec.get(ref);
            }
        }
        return null;
    }

    public Set<String> ids() {
        Set<String> ids = new TreeSet<>();
        for (String s : SECTIONS) {
            JsonNode sec = json.get(s);
            if (sec != null) {
                sec.fieldNames().forEachRemaining(ids::add);
            }
        }
        return ids;
    }

    public String text(String ref, String field) {
        JsonNode n = node(ref);
        return n == null || !n.hasNonNull(field) ? null : n.get(field).asText();
    }

    public String polStatus() { return text("POL-0", "status"); }

    public boolean polIncomplete() { return node("POL-0") != null && node("POL-0").path("incomplete").asBoolean(false); }

    public String dupStatus() { return text("DUP-0", "status"); }

    public String mlStatus() { return text("ML-0", "status"); }

    /** ML-1 risk level when ML-0 SUCCEEDED, else null. */
    public String riskLevel() { return "SUCCEEDED".equals(mlStatus()) ? text("ML-1", "riskLevel") : null; }

    public List<String> ruleIds() { return indexed("policy", POL_N); }

    public List<String> matchIds() { return indexed("duplicate", DUP_N); }

    public List<String> signalIds() { return indexed("ml", ML_N); }

    private List<String> indexed(String section, Pattern p) {
        List<String> out = new ArrayList<>();
        JsonNode sec = json.get(section);
        if (sec != null) {
            sec.fieldNames().forEachRemaining(f -> {
                if (p.matcher(f).matches()) {
                    out.add(f);
                }
            });
        }
        out.sort((a, b) -> Integer.compare(num(a), num(b)));
        return out;
    }

    static int num(String ref) {
        Matcher m = Pattern.compile("-([0-9]+)$").matcher(ref);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    public static boolean isPolRule(String ref) { return POL_N.matcher(ref).matches(); }

    public static boolean isDupMatch(String ref) { return DUP_N.matcher(ref).matches(); }

    public static boolean isMlSignal(String ref) { return ML_N.matcher(ref).matches(); }
}
