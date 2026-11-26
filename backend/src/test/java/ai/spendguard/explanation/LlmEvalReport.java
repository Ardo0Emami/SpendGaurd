package ai.spendguard.explanation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

/** Writes {@code llm-eval-report.md} (per case status, labelled deterministic contract suite) next to the JUnit XML of the llmEval task. */
public class LlmEvalReport implements TestWatcher, AfterAllCallback {

    private static final List<String> ROWS = new ArrayList<>();

    @Override
    public void testSuccessful(ExtensionContext c) { ROWS.add("| " + c.getDisplayName() + " | PASS | |"); }

    @Override
    public void testFailed(ExtensionContext c, Throwable cause) { ROWS.add("| " + c.getDisplayName() + " | FAIL | " + oneLine(cause.getMessage()) + " |"); }

    @Override
    public void testDisabled(ExtensionContext c, Optional<String> reason) { ROWS.add("| " + c.getDisplayName() + " | SKIP | " + reason.orElse("") + " |"); }

    @Override
    public void testAborted(ExtensionContext c, Throwable cause) { ROWS.add("| " + c.getDisplayName() + " | SKIP | aborted |"); }

    private static String oneLine(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('|', '/');
    }

    @Override
    public void afterAll(ExtensionContext context) throws IOException {
        String dir = System.getProperty("llm-eval.report-dir");
        if (dir == null) {
            return;
        }
        ROWS.sort(String::compareTo);
        StringBuilder sb = new StringBuilder("# LLM evaluation report (09 section 11)\n\n")
                .append("Contract suite, deterministic fake provider through the real snapshot builder, prompt, gate and fact renderer.\n")
                .append("Not a live evaluation: no real model was called. Integration-level cases run in `integrationTest` (ExplanationEvalIT).\n\n")
                .append("| Case | Result | Note |\n|---|---|---|\n");
        ROWS.forEach(r -> sb.append(r).append('\n'));
        Files.createDirectories(Path.of(dir));
        Files.writeString(Path.of(dir, "llm-eval-report.md"), sb.toString(), StandardCharsets.UTF_8);
    }
}
