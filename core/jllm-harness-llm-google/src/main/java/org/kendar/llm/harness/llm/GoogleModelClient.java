package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.tools.GoogleNativeTool;
import org.kendar.llm.harness.tools.HarnessTool;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Google Gemini API ({@code generateContent} and {@code streamGenerateContent?alt=sse}) over plain HTTP. The
 * conversation stays in Anthropic content-block JSON and is translated on the way in and out, as for the other
 * clients.
 * <p>
 * The API key travels only in the {@code x-goog-api-key} header, never in the URL, and no message, log line or
 * {@code toString} shows it. The tools of the request that are {@link GoogleNativeTool}s become the native
 * {@code googleSearch}, {@code urlContext} and {@code codeExecution} tools of Google; what Google ran with them comes
 * back as {@code server_tool} blocks (for the agent loop to report and to taint the chat) and, for Search, a short
 * list of source URLs appended as untrusted text.
 */
public class GoogleModelClient implements ConfigurableModelClient {

    /** Content block type of what Google ran on its side: {@code {type, tool, input, result}}, never replayed. */
    public static final String SERVER_TOOL = "server_tool";
    static final int EVENT_TEXT_MAX = 500;
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9._-]+");

    private final LlmSettings cfg;
    private final ObjectMapper mapper;
    private final long backoffBaseMs;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private volatile AuthSource authSource;
    private volatile boolean streaming = true;

    public GoogleModelClient(LlmSettings cfg, ObjectMapper mapper) {
        this(cfg, mapper, 1000L);
    }

    /** @param backoffBaseMs first retry delay when no retry-after header is present (doubles each attempt) */
    public GoogleModelClient(LlmSettings cfg, ObjectMapper mapper, long backoffBaseMs) {
        this.cfg = cfg;
        this.mapper = mapper;
        this.backoffBaseMs = backoffBaseMs;
    }

    /** Headers come from the source (per-user keys, OAuth) instead of the static {@code apiKey}. */
    @Override
    public GoogleModelClient authSource(AuthSource source) {
        this.authSource = source;
        return this;
    }

    /** false: {@link #stream} makes a plain call. Default true. */
    @Override
    public GoogleModelClient streaming(boolean on) {
        this.streaming = on;
        return this;
    }

    private org.kendar.llm.harness.auth.AuthProvider bind() {
        return authSource == null ? null : authSource.bind(org.kendar.llm.harness.auth.CallerScope.current());
    }

    private void checkKey(org.kendar.llm.harness.auth.AuthProvider auth) {
        if (auth == null && (cfg.apiKey() == null || cfg.apiKey().isBlank())) {
            throw new ModelException("Google API key (GEMINI_API_KEY) is not configured");
        }
    }

    @Override
    public ModelResponse complete(ModelRequest req) {
        return complete(req, CancelToken.NONE);
    }

    @Override
    public ModelResponse complete(ModelRequest req, CancelToken cancel) {
        var auth = bind();
        checkKey(auth);
        String payload = serialize(buildBody(req));
        return toResponse(readJson(StreamingCall.send(http, () -> request(false, payload, auth), auth, cancel,
                cfg.maxRetries(), backoffBaseMs, st -> st == 429 || st >= 500, st -> "Gemini API error " + st,
                "Gemini API call failed: ", ResponseHooks.NONE)));
    }

    @Override
    public ModelResponse stream(ModelRequest req, CancelToken cancel, StreamListener listener) {
        if (!streaming || listener == null) return complete(req, cancel);
        var auth = bind();
        checkKey(auth);
        String payload = serialize(buildBody(req));
        JsonNode json = StreamingCall.run(http, () -> request(true, payload, auth), auth, cancel, listener,
                cfg.maxRetries(), backoffBaseMs, cfg.streamIdleSeconds() * 1000L, s -> s == 429 || s >= 500, s -> "Gemini API error " + s,
                "Gemini API call failed: ", ResponseHooks.NONE, () -> this::assemble);
        return toResponse(json);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        return simpleComplete(chatId, system, user, maxTokens, null, null);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens,
                                 java.util.function.Consumer<Usage> usageSink) {
        return simpleComplete(chatId, system, user, maxTokens, null, usageSink);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Double temperature,
                                 java.util.function.Consumer<Usage> usageSink) {
        return SimpleCompletion.run(this, chatId, system, user, maxTokens, temperature, usageSink);
    }

    // ---------------------------------------------------------------- streaming

    /**
     * Rebuilds the body of a non-streamed response from the events: each event is a whole response whose parts
     * continue the previous ones (adjacent text parts are joined), the last one carries the finish reason and usage.
     */
    JsonNode assemble(StreamingCall.Events events, StreamListener listener) throws IOException {
        ArrayNode parts = mapper.createArrayNode();
        ObjectNode candidate = mapper.createObjectNode();
        JsonNode usage = null;
        JsonNode feedback = null;
        boolean any = false;
        int calls = 0;
        for (StreamingCall.Event ev = events.next(); ev != null; ev = events.next()) {
            String data = ev.data().strip();
            if (data.isEmpty() || data.equals("[DONE]")) continue;
            JsonNode chunk;
            try {
                chunk = mapper.readTree(data);
            } catch (IOException e) {
                throw new ModelException("Gemini returned a malformed stream event: " + StreamingCall.truncate(data));
            }
            if (chunk.path("error").isObject()) {
                int code = chunk.path("error").path("code").asInt(0);
                throw new StreamingCall.StreamError("Gemini returned an error: "
                        + StreamingCall.truncate(errorText(chunk.path("error"))), code == 429 || code >= 500);
            }
            any = true;
            if (chunk.path("usageMetadata").isObject()) usage = chunk.get("usageMetadata");
            if (chunk.path("promptFeedback").isObject()) feedback = chunk.get("promptFeedback");
            JsonNode c = chunk.path("candidates").path(0);
            if (c.isMissingNode()) continue;
            for (JsonNode part : c.path("content").path("parts")) {
                if (part.path("text").isTextual() && !part.has("functionCall")) {
                    String t = part.get("text").asText();
                    boolean thought = part.path("thought").asBoolean(false);
                    if (thought) listener.onThinking(0, t);
                    else if (!t.isEmpty()) listener.onText(0, t);
                    JsonNode last = parts.isEmpty() ? null : parts.get(parts.size() - 1);
                    if (last != null && last.path("text").isTextual() && !last.has("functionCall")
                            && last.path("thought").asBoolean(false) == thought && !part.has("thoughtSignature")
                            && !last.has("thoughtSignature")) {
                        ((ObjectNode) last).put("text", last.get("text").asText() + t);
                        continue;
                    }
                } else if (part.path("functionCall").isObject()) {
                    JsonNode fc = part.get("functionCall");
                    calls++;
                    listener.onToolCall(calls, fc.path("id").asText(null), fc.path("name").asText(null),
                            fc.path("args").toString());
                }
                parts.add(part.deepCopy());
            }
            for (String key : new String[]{"finishReason", "groundingMetadata", "urlContextMetadata"}) {
                if (!c.path(key).isMissingNode() && !c.path(key).isNull()) candidate.set(key, c.get(key));
            }
        }
        if (!any) throw new StreamingCall.StreamError("the stream ended before any response event", true);
        ObjectNode json = mapper.createObjectNode();
        ((ObjectNode) candidate.putObject("content").put("role", "model")).set("parts", parts);
        if (!candidate.has("finishReason") && feedback == null) {
            // an event stream that just closes without a finish reason is cut short
            throw new StreamingCall.StreamError("the stream ended before the response was complete", true);
        }
        if (feedback == null || !parts.isEmpty() || candidate.has("finishReason")) json.putArray("candidates").add(candidate);
        if (usage != null) json.set("usageMetadata", usage);
        if (feedback != null) json.set("promptFeedback", feedback);
        return json;
    }

    // ---------------------------------------------------------------- request translation

    ObjectNode buildBody(ModelRequest req) {
        ObjectNode body = mapper.createObjectNode();
        StringBuilder sys = new StringBuilder();
        if (req.pinnedSystem() != null && !req.pinnedSystem().isBlank()) sys.append(req.pinnedSystem());
        if (req.extraSystem() != null && !req.extraSystem().isBlank()) {
            if (!sys.isEmpty()) sys.append("\n\n");
            sys.append(req.extraSystem());
        }
        if (!sys.isEmpty()) {
            body.putObject("systemInstruction").putArray("parts").addObject().put("text", sys.toString());
        }

        ArrayNode contents = body.putArray("contents");
        Map<String, String> names = new HashMap<>();
        if (req.messages() != null) {
            for (JsonNode m : req.messages()) {
                for (JsonNode b : m.path("content")) {
                    if ("tool_use".equals(b.path("type").asText())) names.put(b.path("id").asText(), b.path("name").asText());
                }
            }
            for (JsonNode m : req.messages()) translateMessage(m, contents, names);
        }

        ObjectNode gen = body.putObject("generationConfig");
        gen.put("maxOutputTokens", req.maxTokens() > 0 ? req.maxTokens() : cfg.maxTokens());
        if (req.temperature() != null && req.temperature() >= 0 && req.temperature() <= 2) {
            gen.put("temperature", req.temperature());
        }
        if (req.thinkingLevel() != null) {
            int budget = req.thinkingLevel().anthropicBudget();
            // the Pro models cannot switch thinking off: the smallest budget they take
            if (budget == 0 && cfg.model() != null && cfg.model().toLowerCase(java.util.Locale.ROOT).contains("pro")) {
                budget = 128;
            }
            gen.putObject("thinkingConfig").put("thinkingBudget", budget);
        }

        ArrayNode tools = mapper.createArrayNode();
        EnumSet<GoogleNativeTool.Kind> natives = EnumSet.noneOf(GoogleNativeTool.Kind.class);
        if (cfg.grounding()) natives.add(GoogleNativeTool.Kind.SEARCH);
        ArrayNode decls = mapper.createArrayNode();
        if (req.tools() != null) {
            for (HarnessTool t : req.tools()) {
                if (t instanceof GoogleNativeTool g) {
                    natives.add(g.which());
                    continue;
                }
                ObjectNode d = decls.addObject();
                d.put("name", t.name());
                d.put("description", t.description());
                d.set("parametersJsonSchema", t.inputSchema());
            }
        }
        if (!decls.isEmpty()) tools.addObject().set("functionDeclarations", decls);
        for (GoogleNativeTool.Kind k : natives) {
            tools.addObject().putObject(switch (k) {
                case SEARCH -> "googleSearch";
                case URL_CONTEXT -> "urlContext";
                case CODE_EXECUTION -> "codeExecution";
            });
        }
        if (!tools.isEmpty()) body.set("tools", tools);

        String tc = req.toolChoice();
        if (!decls.isEmpty() && tc != null && !tc.isBlank() && !"auto".equalsIgnoreCase(tc)) {
            ObjectNode fcc = body.putObject("toolConfig").putObject("functionCallingConfig");
            if ("any".equalsIgnoreCase(tc)) fcc.put("mode", "ANY");
            else if ("none".equalsIgnoreCase(tc)) fcc.put("mode", "NONE");
            else {
                fcc.put("mode", "ANY");
                fcc.putArray("allowedFunctionNames").add(tc);
            }
        }
        return body;
    }

    private void translateMessage(JsonNode msg, ArrayNode out, Map<String, String> names) {
        String role = "assistant".equals(msg.path("role").asText()) ? "model" : "user";
        JsonNode content = msg.path("content");
        ArrayNode parts = mapper.createArrayNode();
        if (content.isTextual()) {
            if (!content.asText().isEmpty()) parts.addObject().put("text", content.asText());
        } else if (content.isArray()) {
            Map<String, String> signatures = new HashMap<>();
            for (JsonNode b : content) {
                if ("thinking".equals(b.path("type").asText()) && b.hasNonNull(ProviderNames.GOOGLE_SIGNATURE_FIELD)) {
                    signatures.put(b.path("for").asText(), b.get(ProviderNames.GOOGLE_SIGNATURE_FIELD).asText());
                }
            }
            for (JsonNode b : content) {
                switch (b.path("type").asText()) {
                    case "text" -> {
                        if (!b.path("text").asText("").isEmpty()) parts.addObject().put("text", b.path("text").asText());
                    }
                    case "tool_use" -> {
                        ObjectNode p = parts.addObject();
                        ObjectNode fc = p.putObject("functionCall");
                        fc.put("name", b.path("name").asText());
                        JsonNode input = b.path("input");
                        fc.set("args", input.isObject() ? input : mapper.createObjectNode());
                        String sig = signatures.get(b.path("id").asText());
                        if (sig != null) p.put("thoughtSignature", sig);
                    }
                    case "tool_result" -> {
                        ObjectNode fr = parts.addObject().putObject("functionResponse");
                        String id = b.path("tool_use_id").asText();
                        fr.put("name", names.getOrDefault(id, "tool"));
                        String text = flatten(b.path("content"));
                        fr.putObject("response").put(b.path("is_error").asBoolean(false) ? "error" : "result", text);
                    }
                    default -> { } // thinking, server_tool and anything foreign are never sent
                }
            }
        }
        if (parts.isEmpty()) return;
        JsonNode last = out.isEmpty() ? null : out.get(out.size() - 1);
        if (last != null && role.equals(last.path("role").asText())) { // one content per turn of the same role
            ((ArrayNode) last.get("parts")).addAll(parts);
            return;
        }
        ObjectNode c = out.addObject();
        c.put("role", role);
        c.set("parts", parts);
    }

    private static String flatten(JsonNode c) {
        if (c == null || c.isMissingNode() || c.isNull()) return "";
        if (c.isTextual()) return c.asText();
        if (c.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode p : c) {
                if (p.isTextual()) sb.append(p.asText());
                else if (p.has("text")) sb.append(p.path("text").asText());
            }
            return sb.toString();
        }
        return c.toString();
    }

    // ---------------------------------------------------------------- response translation

    ModelResponse toResponse(JsonNode json) {
        JsonNode error = json.path("error");
        if (!error.isMissingNode() && !error.isNull()) {
            throw new ModelException("Gemini returned an error: " + StreamingCall.truncate(errorText(error)));
        }
        JsonNode candidate = json.path("candidates").path(0);
        if (candidate.isMissingNode()) {
            String reason = json.path("promptFeedback").path("blockReason").asText("");
            if (!reason.isEmpty()) {
                throw new ModelException("Gemini blocked the prompt: " + GoogleSources.text(reason, 80));
            }
            throw new ModelException("Gemini returned no candidates: " + StreamingCall.truncate(json.toString()));
        }
        ArrayNode content = mapper.createArrayNode();
        StringBuilder text = new StringBuilder();
        StringBuilder code = new StringBuilder();
        StringBuilder codeOut = new StringBuilder();
        boolean hasCalls = false;
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (part.path("functionCall").isObject()) {
                flushText(content, text);
                JsonNode fc = part.get("functionCall");
                String name = fc.path("name").asText("");
                if (name.isEmpty()) continue;
                hasCalls = true;
                String id = fc.path("id").asText("");
                if (id.isBlank()) id = "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
                if (part.hasNonNull("thoughtSignature")) {
                    ObjectNode sig = content.addObject();
                    sig.put("type", "thinking");
                    sig.put("thinking", "");
                    sig.put(ProviderNames.GOOGLE_SIGNATURE_FIELD, part.get("thoughtSignature").asText());
                    sig.put("for", id);
                }
                ObjectNode tu = content.addObject();
                tu.put("type", "tool_use");
                tu.put("id", id);
                tu.put("name", name);
                tu.set("input", fc.path("args").isObject() ? fc.get("args") : mapper.createObjectNode());
            } else if (part.path("executableCode").isObject()) {
                code.append(part.get("executableCode").path("code").asText(""));
            } else if (part.path("codeExecutionResult").isObject()) {
                JsonNode r = part.get("codeExecutionResult");
                codeOut.append(r.path("outcome").asText("")).append(": ").append(r.path("output").asText("")).append('\n');
            } else if (part.path("text").isTextual()) {
                if (part.path("thought").asBoolean(false)) {
                    flushText(content, text);
                    ObjectNode th = content.addObject();
                    th.put("type", "thinking");
                    th.put("thinking", part.get("text").asText());
                } else {
                    text.append(part.get("text").asText());
                }
            }
        }
        flushText(content, text);

        List<String> urls = GoogleSources.urls(candidate.path("groundingMetadata"));
        JsonNode queries = candidate.path("groundingMetadata").path("webSearchQueries");
        if (!urls.isEmpty() || (queries.isArray() && !queries.isEmpty())) {
            StringBuilder q = new StringBuilder();
            for (JsonNode n : queries) {
                if (q.length() > 0) q.append("; ");
                q.append(GoogleSources.text(n.asText(""), 100));
            }
            serverTool(content, GoogleNativeTool.Kind.SEARCH, q.toString(), String.join("\n", urls));
            String sources = GoogleSources.render(urls);
            if (!sources.isEmpty()) content.addObject().put("type", "text").put("text", sources);
        }
        JsonNode ctx = candidate.path("urlContextMetadata").path("urlMetadata");
        if (ctx.isArray() && !ctx.isEmpty()) {
            StringBuilder in = new StringBuilder();
            StringBuilder res = new StringBuilder();
            for (JsonNode m : ctx) {
                String u = GoogleSources.clean(m.path("retrievedUrl").asText(""));
                if (u == null) continue;
                if (in.length() > 0) in.append('\n');
                in.append(u);
                if (res.length() > 0) res.append('\n');
                res.append(GoogleSources.text(m.path("urlRetrievalStatus").asText(""), 60));
            }
            if (in.length() > 0) serverTool(content, GoogleNativeTool.Kind.URL_CONTEXT, in.toString(), res.toString());
        }
        if (code.length() > 0 || codeOut.length() > 0) {
            serverTool(content, GoogleNativeTool.Kind.CODE_EXECUTION, code.toString(), codeOut.toString());
        }

        String finish = candidate.path("finishReason").asText("");
        String stop = switch (finish) {
            case "MAX_TOKENS" -> "max_tokens";
            case "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY" -> "refusal";
            default -> "end_turn";
        };
        if (hasCalls && !"max_tokens".equals(stop)) stop = "tool_use";
        long thinkingChars = 0;
        for (JsonNode b : content) {
            if ("thinking".equals(b.path("type").asText())) thinkingChars += b.path("thinking").asText("").length();
        }
        return new ModelResponse(content, stop, usage(json.path("usageMetadata")).withReasoningText(thinkingChars));
    }

    private void flushText(ArrayNode content, StringBuilder text) {
        if (text.isEmpty()) return;
        content.addObject().put("type", "text").put("text", text.toString());
        text.setLength(0);
    }

    /** What Google ran, capped and cleaned; the agent loop reports it and taints the chat, then drops the block. */
    private void serverTool(ArrayNode content, GoogleNativeTool.Kind kind, String input, String result) {
        ObjectNode b = content.addObject();
        b.put("type", SERVER_TOOL);
        b.put("tool", kind.toolName());
        b.put("input", GoogleSources.text(input, EVENT_TEXT_MAX));
        b.put("result", GoogleSources.text(result, EVENT_TEXT_MAX));
    }

    private static Usage usage(JsonNode u) {
        if (u == null || !u.isObject()) return Usage.ZERO;
        long prompt = u.path("promptTokenCount").asLong(0);
        long cached = Math.min(prompt, u.path("cachedContentTokenCount").asLong(0));
        long thoughts = u.path("thoughtsTokenCount").asLong(0);
        long out = u.path("candidatesTokenCount").asLong(0) + thoughts;
        return new Usage(prompt - cached, out, cached, 0, thoughts, 0, 0, 0);
    }

    private static String errorText(JsonNode error) {
        String message = error.path("message").asText("");
        if (message.isBlank()) return error.toString();
        String status = error.path("status").asText("");
        return status.isEmpty() ? message : message + " (" + status + ")";
    }

    // ---------------------------------------------------------------- transport

    private String serialize(ObjectNode body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new ModelException("Cannot serialize request", e);
        }
    }

    /** The key is only ever a header, never part of the URL. */
    private HttpRequest request(boolean stream, String payload, org.kendar.llm.harness.auth.AuthProvider auth) {
        String model = cfg.model() == null ? "" : cfg.model().strip();
        if (model.startsWith("models/")) model = model.substring("models/".length());
        if (!MODEL.matcher(model).matches()) {
            throw new ModelException("Invalid Gemini model name '" + GoogleSources.text(model, 60) + "'");
        }
        String url = cfg.baseUrl().replaceAll("/+$", "") + "/models/" + model
                + (stream ? ":streamGenerateContent?alt=sse" : ":generateContent");
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(1, cfg.timeoutSeconds())))
                .header("content-type", "application/json");
        if (auth != null) {
            try {
                auth.headers().forEach(rb::header);
            } catch (org.kendar.llm.harness.auth.LoginRequiredException e) {
                throw e; // the user has to connect: not a failed call
            } catch (RuntimeException e) { // boundary: any auth provider failure becomes a ModelException
                throw new ModelException("Authentication failed: " + e.getMessage(), e);
            }
        } else {
            rb.header("x-goog-api-key", cfg.apiKey());
        }
        return rb.POST(HttpRequest.BodyPublishers.ofString(payload)).build();
    }

    /** A 200 body must be a JSON object; anything else (HTML from a proxy or a wrong baseUrl) fails at once. */
    private JsonNode readJson(String body) {
        try {
            JsonNode json = body == null ? null : mapper.readTree(body);
            if (json != null && json.isObject()) return json;
        } catch (IOException e) {
            // not JSON: reported below
        }
        throw new ModelException("Gemini returned a non-JSON response (check baseUrl): " + StreamingCall.truncate(body));
    }

    /** Never shows the API key. */
    @Override
    public String toString() {
        return "GoogleModelClient[" + cfg + "]";
    }
}
