package ai.spendguard.explanation.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** The versioned classpath resources of 09 section 4.1 and their combined SHA-256 (pinned by a unit test). */
public final class Resources {

    public static final String PROMPT_VERSION = "expl-v2";
    public static final String TEMPLATE_VERSION = "fact-templates-v1";
    static final List<String> FILES = List.of("prompts/expl-v2.system.txt", "prompts/expl-v2.schema.json",
            "prompts/fact-templates-v1.json", "prompts/forbidden-lexicon-v2.json");

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Resources INSTANCE = new Resources();

    private final String systemPrompt;
    private final String schemaJson;
    private final JsonNode schema;
    private final JsonNode templates;
    private final JsonNode lexicon;
    private final String sha256;

    private Resources() {
        try {
            byte[] sys = lf(read(FILES.get(0)));
            byte[] sch = lf(read(FILES.get(1)));
            byte[] tpl = lf(read(FILES.get(2)));
            byte[] lex = lf(read(FILES.get(3)));
            systemPrompt = new String(sys, StandardCharsets.UTF_8);
            schemaJson = new String(sch, StandardCharsets.UTF_8);
            schema = MAPPER.readTree(sch);
            templates = MAPPER.readTree(tpl);
            lexicon = MAPPER.readTree(lex);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] b : List.of(sys, sch, tpl, lex)) {
                md.update(b);
            }
            sha256 = HexFormat.of().formatHex(md.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Resources get() {
        return INSTANCE;
    }

    /** Line endings must not change the pinned hash (Windows checkouts). */
    private static byte[] lf(byte[] b) {
        return new String(b, StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] read(String path) throws IOException {
        try (InputStream in = Resources.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IOException("missing resource " + path);
            }
            return in.readAllBytes();
        }
    }

    public String systemPrompt() { return systemPrompt; }

    public String schemaJson() { return schemaJson; }

    public JsonNode schema() { return schema; }

    public JsonNode templates() { return templates; }

    public JsonNode lexicon() { return lexicon; }

    /** SHA-256 over system prompt, schema, fact templates and lexicon (in that order), hex. */
    public String sha256() { return sha256; }
}
