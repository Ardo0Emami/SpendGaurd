package ai.spendguard.explanation.provider;

import ai.spendguard.explanation.provider.ClaudeExplanationProvider.ClaudeTransport;
import ai.spendguard.explanation.provider.ClaudeExplanationProvider.RawResponse;
import ai.spendguard.explanation.provider.ClaudeExplanationProvider.TransportException;
import ai.spendguard.explanation.provider.ExplanationProvider.ProviderRequest;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.anthropic.models.messages.ToolChoiceTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The real HTTP attempt through the official Anthropic Java SDK. SDK retries are disabled (the adapter owns attempts, backoff and the
 * budget). The API key comes from the supplier (environment {@code ANTHROPIC_API_KEY}) and is never logged or stored.
 */
public class SdkClaudeTransport implements ClaudeTransport {

    public static final String TOOL_NAME = "submit_explanation";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Supplier<String> apiKey;
    private final String model;
    private final boolean forceToolChoice;
    private volatile AnthropicClient client;
    private volatile String clientKey;

    /**
     * Sampling parameters (temperature) are not sent: the SDK no longer exposes them and current models reject non-default values (09 5.2
     * {@code send-temperature} is therefore always off).
     * @param forceToolChoice   force {@code tool_choice} to the tool; newer models reject forced tool choice with a 400, so the default
     *                          is auto plus a strict tool plus the system prompt rule "respond only by calling the tool"
     */
    public SdkClaudeTransport(Supplier<String> apiKey, String model, boolean forceToolChoice) {
        this.apiKey = apiKey;
        this.model = model;
        this.forceToolChoice = forceToolChoice;
    }

    @Override
    public boolean hasCredentials() {
        String k = apiKey.get();
        return k != null && !k.isBlank();
    }

    private AnthropicClient client() {
        String k = apiKey.get();
        AnthropicClient c = client;
        if (c == null || !k.equals(clientKey)) {
            synchronized (this) {
                c = AnthropicOkHttpClient.builder().apiKey(k).maxRetries(0).build();
                client = c;
                clientKey = k;
            }
        }
        return c;
    }

    /** The request exactly as sent (public so a contract test can assert model, forced tool use and parameters). */
    public MessageCreateParams params(ProviderRequest req) {
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(model)
                .maxTokens(req.maxTokens())
                .system(req.systemPrompt())
                .addUserMessage(req.userMessage())
                .addTool(tool(req.toolSchemaJson()));
        if (forceToolChoice) {
            b.toolChoice(ToolChoiceTool.builder().name(TOOL_NAME).build());
        } else {
            b.toolChoice(ToolChoiceAuto.builder().build());
        }
        return b.build();
    }

    private static Tool tool(String schemaJson) {
        try {
            JsonNode schema = MAPPER.readTree(schemaJson);
            Map<String, JsonValue> props = new LinkedHashMap<>();
            schema.get("properties").fields().forEachRemaining(e -> props.put(e.getKey(), JsonValue.fromJsonNode(e.getValue())));
            List<String> required = MAPPER.convertValue(schema.get("required"), new com.fasterxml.jackson.core.type.TypeReference<>() { });
            return Tool.builder().name(TOOL_NAME)
                    .description("Submit the structured explanation of the evidence snapshot.")
                    .inputSchema(Tool.InputSchema.builder()
                            .properties(Tool.InputSchema.Properties.builder().additionalProperties(props).build())
                            .required(required)
                            .putAdditionalProperty("additionalProperties", JsonValue.from(false))
                            .build())
                    .strict(true)
                    .build();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("tool schema resource is invalid", e);
        }
    }

    @Override
    public RawResponse send(ProviderRequest req, Duration attemptTimeout) throws TransportException {
        try {
            Message m = client().messages().create(params(req), RequestOptions.builder().timeout(attemptTimeout).build());
            String toolInput = null;
            for (var block : m.content()) {
                if (block.isToolUse() && TOOL_NAME.equals(block.asToolUse().name())) {
                    toolInput = MAPPER.writeValueAsString(block.asToolUse()._input());
                    break;
                }
            }
            String stop = m.stopReason().map(Object::toString).orElse(null);
            return new RawResponse(toolInput, m.model().asString(), stop, (int) m.usage().inputTokens(), (int) m.usage().outputTokens(), m._id().asString().orElse(null));
        } catch (AnthropicServiceException e) {
            Duration retryAfter = e.headers().values("retry-after").stream().findFirst().map(SdkClaudeTransport::seconds).orElse(null);
            throw new TransportException(e.statusCode(), retryAfter);
        } catch (AnthropicIoException e) {
            throw new TransportException(e.getCause() instanceof SocketTimeoutException ? -1 : 0, null);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new TransportException(400, null);
        }
    }

    private static Duration seconds(String v) {
        try {
            return Duration.ofSeconds(Long.parseLong(v.trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
