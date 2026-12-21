package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.tools.HarnessTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * OpenAI Chat Completions client (OpenAI, Qwen/DashScope, vLLM, Ollama, llama.cpp server...).
 * Conversation state stays in Anthropic content-block JSON; it is translated on the way in and out.
 * Prompt caching and thinking are Anthropic-only and ignored here.
 */
public class OpenAiCompatModelClient implements ConfigurableModelClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatModelClient.class);
    private static final String LLAMACPP = "llamacpp";
    private static final String OLLAMA = "ollama";

    private final LlmSettings cfg;
    private final ObjectMapper mapper;
    private final long backoffBaseMs;
    private volatile AuthSource authSource;

    /** Headers come from the source (per-user keys, OAuth) instead of the static {@code apiKey}. */
    @Override
    public OpenAiCompatModelClient authSource(AuthSource source) {
        this.authSource = source;
        return this;
    }

    /** The credentials of this call: the caller is read once, here. */
    private org.kendar.llm.harness.auth.AuthProvider bind() {
        return authSource == null ? null : authSource.bind(org.kendar.llm.harness.auth.CallerScope.current());
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private volatile boolean streaming = true;

    /** false: {@link #stream} makes a plain call (servers whose streaming misbehaves). Default true. */
    @Override
    public OpenAiCompatModelClient streaming(boolean on) {
        this.streaming = on;
        return this;
    }

    /** Ollama's OpenAI-compatible endpoint at {@link ProviderNames#OLLAMA_URL}; no API key. */
    public static ModelClient ollama(String model, ObjectMapper mapper) {
        return ollama(ProviderNames.OLLAMA_URL, model, mapper);
    }

    public static ModelClient ollama(String baseUrl, String model, ObjectMapper mapper) {
        return new OpenAiCompatModelClient(ModelClients.ollamaSettings(baseUrl, model), mapper);
    }

    public OpenAiCompatModelClient(LlmSettings cfg, ObjectMapper mapper) {
        this(cfg, mapper, 1000L);
    }

    /** @param backoffBaseMs first retry delay when no retry-after header is present (doubles each attempt) */
    public OpenAiCompatModelClient(LlmSettings cfg, ObjectMapper mapper, long backoffBaseMs) {
        this.cfg = cfg;
        this.mapper = mapper;
        this.backoffBaseMs = backoffBaseMs;
    }

    @Override
    public ModelResponse complete(ModelRequest req) {
        return complete(req, CancelToken.NONE);
    }

    @Override
    public ModelResponse complete(ModelRequest req, CancelToken cancel) {
        var auth = bind();
        if (auth == null && cfg.requireApiKey() && (cfg.apiKey() == null || cfg.apiKey().isBlank())) {
            throw new ModelException("API key for LLM provider '" + cfg.name() + "' is not configured");
        }
        ObjectNode body = buildBody(req);
        decorate(body, req, auth);
        for (int attempt = 0; ; attempt++) {
            try {
                return parseResponse(send(body, cancel, auth));
            } catch (ModelException e) {
                if (attempt < 3 && adaptToRejection(body, e)) continue;
                throw e;
            }
        }
    }

    @Override
    public ModelResponse stream(ModelRequest req, CancelToken cancel, StreamListener listener) {
        if (!streaming || listener == null) return complete(req, cancel);
        var auth = bind();
        if (auth == null && cfg.requireApiKey() && (cfg.apiKey() == null || cfg.apiKey().isBlank())) {
            throw new ModelException("API key for LLM provider '" + cfg.name() + "' is not configured");
        }
        ObjectNode body = buildBody(req);
        decorate(body, req, auth);
        body.put("stream", true);
        body.putObject("stream_options").put("include_usage", true);
        for (int attempt = 0; ; attempt++) {
            String payload;
            try {
                payload = mapper.writeValueAsString(body);
            } catch (IOException e) {
                throw new ModelException("Cannot serialize request", e);
            }
            try {
                return parseResponse(StreamingCall.run(http, () -> request(payload, auth), auth, cancel, listener,
                        cfg.maxRetries(), backoffBaseMs, cfg.streamIdleSeconds() * 1000L, s -> s == 429 || s >= 500,
                        s -> cfg.name() + " API error " + s, cfg.name() + " API call failed: ",
                        hooks(), () -> this::assemble));
            } catch (ModelException e) {
                if (e instanceof StreamingCall.AfterFirstDelta) throw e;
                // a server that does not know stream_options gets a retry without it
                if (attempt < 3 && body.has("stream_options") && e.getMessage() != null
                        && e.getMessage().contains("API error 400") && e.getMessage().contains("stream_options")) {
                    body.remove("stream_options");
                    continue;
                }
                if (attempt < 3 && adaptToRejection(body, e)) continue;
                throw e;
            }
        }
    }

    /**
     * Rebuilds the body of a non-streamed chat completion from the chunks: the text, the reasoning and the arguments
     * of each tool call (by index) are concatenated; the last chunk may carry the usage (some servers send none).
     */
    JsonNode assemble(StreamingCall.Events events, StreamListener listener) throws IOException {
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        java.util.TreeMap<Integer, ObjectNode> calls = new java.util.TreeMap<>();
        java.util.Map<Integer, StringBuilder> args = new java.util.HashMap<>();
        String finish = null;
        JsonNode usage = null;
        boolean any = false;
        for (StreamingCall.Event ev = events.next(); ev != null; ev = events.next()) {
            String data = ev.data().strip();
            if (data.equals("[DONE]")) return assembled(text, reasoning, calls, args, finish, usage);
            JsonNode chunk;
            try {
                chunk = mapper.readTree(data);
            } catch (IOException e) {
                throw new ModelException(cfg.name() + " returned a malformed stream chunk: " + StreamingCall.truncate(data));
            }
            JsonNode error = chunk.path("error");
            if (!error.isMissingNode() && !error.isNull()) {
                ModelException classified = hooks().classifyOk(data);
                if (classified != null) throw classified;
                throw new StreamingCall.StreamError(cfg.name() + " returned an error: " + StreamingCall.truncate(errorText(error)),
                        false);
            }
            any = true;
            if (chunk.path("usage").isObject()) usage = chunk.get("usage");
            JsonNode choice = chunk.path("choices").path(0);
            if (choice.isMissingNode()) continue;
            JsonNode delta = choice.path("delta");
            String c = delta.path("content").isTextual() ? delta.get("content").asText() : "";
            if (!c.isEmpty()) {
                text.append(c);
                listener.onText(0, c);
            }
            String r = delta.path("reasoning_content").isTextual() ? delta.get("reasoning_content").asText()
                    : delta.path("reasoning").isTextual() ? delta.get("reasoning").asText() : "";
            if (!r.isEmpty()) {
                reasoning.append(r);
                listener.onThinking(0, r);
            }
            for (JsonNode tc : delta.path("tool_calls")) {
                int i = tc.path("index").asInt(calls.size());
                ObjectNode call = calls.computeIfAbsent(i, k -> {
                    ObjectNode n = mapper.createObjectNode();
                    n.put("id", "");
                    n.put("type", "function");
                    n.putObject("function").put("name", "");
                    return n;
                });
                String id = tc.path("id").asText("");
                if (!id.isEmpty() && call.path("id").asText("").isEmpty()) call.put("id", id);
                String name = tc.path("function").path("name").asText("");
                // the name comes whole in the first chunk of the call; a server that repeats it is not doubled
                if (!name.isEmpty() && call.path("function").path("name").asText("").isEmpty()) {
                    ((ObjectNode) call.get("function")).put("name", name);
                }
                String part = tc.path("function").path("arguments").isTextual()
                        ? tc.path("function").path("arguments").asText() : "";
                args.computeIfAbsent(i, k -> new StringBuilder()).append(part);
                listener.onToolCall(i + 1, id.isEmpty() ? null : id, name.isEmpty() ? null : name, part);
            }
            String fr = choice.path("finish_reason").asText("");
            if (!fr.isEmpty() && !"null".equals(fr)) finish = fr;
        }
        // no [DONE]: some servers just close the stream after the last chunk
        if (any && finish != null) return assembled(text, reasoning, calls, args, finish, usage);
        throw new StreamingCall.StreamError("the stream ended before the response was complete", true);
    }

    private JsonNode assembled(StringBuilder text, StringBuilder reasoning, java.util.TreeMap<Integer, ObjectNode> calls,
                               java.util.Map<Integer, StringBuilder> args, String finish, JsonNode usage) {
        ObjectNode json = mapper.createObjectNode();
        ObjectNode choice = json.putArray("choices").addObject();
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        if (text.isEmpty()) message.putNull("content");
        else message.put("content", text.toString());
        if (!reasoning.isEmpty()) message.put("reasoning_content", reasoning.toString());
        if (!calls.isEmpty()) {
            ArrayNode tc = message.putArray("tool_calls");
            for (var e : calls.entrySet()) {
                StringBuilder a = args.get(e.getKey());
                ((ObjectNode) e.getValue().get("function")).put("arguments", a == null ? "" : a.toString());
                tc.add(e.getValue());
            }
        }
        if (finish != null) choice.put("finish_reason", finish);
        if (usage != null) json.set("usage", usage);
        return json;
    }

    /**
     * A model that rejects an optional parameter gets a retry without it; a rejected "minimal"/"none" reasoning
     * effort first steps down to "low". Returns true when the body was changed.
     */
    private boolean adaptToRejection(ObjectNode body, ModelException e) {
        if (e.getMessage() == null || !e.getMessage().contains("API error 400")) return false;
        String msg = e.getMessage().toLowerCase();
        if (body.has("temperature") && msg.contains("temperature")) {
            log.warn("{} rejected temperature; retrying without it", cfg.name());
            body.remove("temperature");
            return true;
        }
        if (body.has("chat_template_kwargs") && msg.contains("chat_template_kwargs")) {
            log.warn("{} rejected chat_template_kwargs; retrying without it", cfg.name());
            body.remove("chat_template_kwargs");
            return true;
        }
        if (body.has("reasoning_effort") && msg.contains("reasoning")) {
            String effort = body.path("reasoning_effort").asText();
            if ("minimal".equals(effort) || "none".equals(effort)) {
                log.warn("{} rejected reasoning_effort '{}'; stepping down to 'low'", cfg.name(), effort);
                body.put("reasoning_effort", "low");
            } else {
                log.warn("{} rejected reasoning_effort '{}'; retrying without it", cfg.name(), effort);
                body.remove("reasoning_effort");
            }
            return true;
        }
        return false;
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        return simpleComplete(chatId, system, user, maxTokens, null);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, java.util.function.Consumer<Usage> usageSink) {
        return simpleComplete(chatId, system, user, maxTokens, null, usageSink);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Double temperature,
                                 java.util.function.Consumer<Usage> usageSink) {
        return SimpleCompletion.run(this, chatId, system, user, maxTokens, temperature, usageSink);
    }

    // ---------------------------------------------------------------- request translation

    ObjectNode buildBody(ModelRequest req) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", cfg.model());
        int maxTokens = req.maxTokens() > 0 ? req.maxTokens() : cfg.maxTokens();
        body.put(cfg.useMaxCompletionTokens() ? "max_completion_tokens" : "max_tokens", maxTokens);
        if (req.temperature() != null && req.temperature() >= 0 && req.temperature() <= 2) {
            body.put("temperature", req.temperature());
        }
        if (req.thinkingLevel() != null) {
            if (usesTemplateSwitch(req.thinkingLevel())) {
                body.putObject("chat_template_kwargs").put("enable_thinking", req.thinkingLevel() != ThinkingLevel.MINIMAL);
            } else {
                body.put("reasoning_effort", req.thinkingLevel().reasoningEffort(cfg.name()));
            }
        }

        ArrayNode out = body.putArray("messages");
        StringBuilder sys = new StringBuilder();
        if (req.pinnedSystem() != null && !req.pinnedSystem().isBlank()) sys.append(req.pinnedSystem());
        if (req.extraSystem() != null && !req.extraSystem().isBlank()) {
            if (!sys.isEmpty()) sys.append("\n\n");
            sys.append(req.extraSystem());
        }
        if (!sys.isEmpty()) {
            ObjectNode s = out.addObject();
            s.put("role", "system");
            s.put("content", sys.toString());
        }

        if (req.messages() != null) {
            for (JsonNode msg : req.messages()) translateMessage(msg, out);
        }

        if (req.tools() != null && !req.tools().isEmpty()) {
            ArrayNode tools = body.putArray("tools");
            for (HarnessTool t : req.tools()) {
                ObjectNode tool = tools.addObject();
                tool.put("type", "function");
                ObjectNode fn = tool.putObject("function");
                fn.put("name", t.name());
                fn.put("description", t.description());
                fn.set("parameters", t.inputSchema());
            }
            String tc = req.toolChoice();
            if (tc != null && !tc.isBlank() && !"auto".equalsIgnoreCase(tc)) {
                if ("any".equalsIgnoreCase(tc)) body.put("tool_choice", "required");
                else if ("none".equalsIgnoreCase(tc)) body.put("tool_choice", "none");
                else {
                    ObjectNode c = body.putObject("tool_choice");
                    c.put("type", "function");
                    c.putObject("function").put("name", tc);
                }
            }
            if (req.disableParallelToolUse()) body.put("parallel_tool_calls", false);
        }
        return body;
    }

    /**
     * Qwen and Gemma switch thinking through a variable of their chat template on every server, and no
     * {@code reasoning_effort} goes with it (servers ignore it or reject the combination). Turning thinking off on
     * Ollama is the exception: it takes {@code reasoning_effort: none}. llama.cpp does not map
     * {@code reasoning_effort} for every model, so there thinking is turned off through the template for any model.
     */
    private boolean usesTemplateSwitch(ThinkingLevel level) {
        String model = cfg.model() == null ? "" : cfg.model().toLowerCase(java.util.Locale.ROOT);
        boolean templateModel = model.contains("qwen") || model.contains("gemma");
        if (level != ThinkingLevel.MINIMAL) return templateModel;
        return LLAMACPP.equals(cfg.name()) || templateModel && !OLLAMA.equals(cfg.name());
    }

    private void translateMessage(JsonNode msg, ArrayNode out) {
        String role = msg.path("role").asText();
        JsonNode content = msg.path("content");
        if (content.isTextual()) {
            ObjectNode o = out.addObject();
            o.put("role", role);
            o.put("content", content.asText());
            return;
        }
        if (!content.isArray()) return;

        if ("assistant".equals(role)) {
            StringBuilder text = new StringBuilder();
            ArrayNode calls = mapper.createArrayNode();
            for (JsonNode b : content) {
                String type = b.path("type").asText();
                if ("text".equals(type)) {
                    text.append(b.path("text").asText());
                } else if ("tool_use".equals(type)) {
                    ObjectNode c = calls.addObject();
                    c.put("id", b.path("id").asText());
                    c.put("type", "function");
                    ObjectNode fn = c.putObject("function");
                    fn.put("name", b.path("name").asText());
                    JsonNode input = b.has("input") ? b.get("input") : mapper.createObjectNode();
                    fn.put("arguments", input.toString());
                }
            }
            ObjectNode o = out.addObject();
            o.put("role", "assistant");
            if (text.isEmpty() && !calls.isEmpty()) o.putNull("content");
            else o.put("content", text.toString());
            if (!calls.isEmpty()) o.set("tool_calls", calls);
        } else {
            // user: tool results become role=tool messages (must directly follow the assistant tool_calls)
            StringBuilder text = new StringBuilder();
            for (JsonNode b : content) {
                String type = b.path("type").asText();
                if ("tool_result".equals(type)) {
                    ObjectNode o = out.addObject();
                    o.put("role", "tool");
                    o.put("tool_call_id", b.path("tool_use_id").asText());
                    String t = flatten(b.path("content"));
                    if (b.path("is_error").asBoolean(false) && !t.startsWith("Error")) t = "Error: " + t;
                    o.put("content", t);
                } else if ("text".equals(type)) {
                    if (!text.isEmpty()) text.append("\n");
                    text.append(b.path("text").asText());
                }
            }
            if (!text.isEmpty()) {
                ObjectNode o = out.addObject();
                o.put("role", role);
                o.put("content", text.toString());
            }
        }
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

    ModelResponse parseResponse(JsonNode json) {
        // gateways (OpenRouter, LiteLLM...) report some failures as 200 with an error object or no choices
        JsonNode error = json.path("error");
        if (!error.isMissingNode() && !error.isNull()) {
            ModelException classified = hooks().classifyOk(json.toString());
            if (classified != null) throw classified;
            throw new ModelException(cfg.name() + " returned an error: " + StreamingCall.truncate(errorText(error)));
        }
        JsonNode choices = json.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new ModelException(cfg.name() + " returned no choices: " + StreamingCall.truncate(json.toString()));
        }
        ArrayNode content = mapper.createArrayNode();
        JsonNode choice = choices.path(0);
        JsonNode message = choice.path("message");

        String text = flatten(message.path("content"));
        if (!text.isEmpty()) {
            ObjectNode t = content.addObject();
            t.put("type", "text");
            t.put("text", text);
        }
        boolean hasCalls = false;
        JsonNode calls = message.path("tool_calls");
        if (calls.isArray()) {
            for (JsonNode c : calls) {
                JsonNode fn = c.path("function");
                String name = fn.path("name").asText("");
                if (name.isEmpty()) continue;
                hasCalls = true;
                ObjectNode tu = content.addObject();
                tu.put("type", "tool_use");
                String id = c.path("id").asText("");
                tu.put("id", id.isBlank() ? "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24) : id);
                tu.put("name", name);
                tu.set("input", parseArguments(fn.path("arguments")));
            }
        }

        String finish = choice.path("finish_reason").asText("");
        String stop = switch (finish) {
            case "tool_calls", "function_call" -> "tool_use";
            case "length" -> "max_tokens";
            case "content_filter" -> "refusal";
            default -> "end_turn";
        };
        if (hasCalls && "end_turn".equals(stop)) stop = "tool_use"; // some local servers report "stop"
        if (!hasCalls && "tool_use".equals(stop)) stop = "end_turn";
        if ("max_tokens".equals(stop) && !hasCalls) content = recoverCutTextCall(content, text);

        String reasoning = message.path("reasoning_content").isTextual() ? message.get("reasoning_content").asText()
                : message.path("reasoning").isTextual() ? message.get("reasoning").asText() : "";
        return new ModelResponse(content, stop, parseUsage(json.path("usage")).withReasoningText(reasoning.length()));
    }

    /** The message of an {@code error} field: an object with {@code message} (and maybe {@code code}), or plain text. */
    private static String errorText(JsonNode error) {
        if (error.isTextual()) return error.asText();
        String message = error.path("message").asText("");
        if (message.isBlank()) return error.toString();
        JsonNode code = error.path("code");
        return code.isMissingNode() || code.isNull() ? message : message + " (code " + code.asText() + ")";
    }

    /** A 200 body must be a JSON object; anything else (HTML from a proxy or a wrong baseUrl) fails at once. */
    private JsonNode readJson(String body) {
        try {
            JsonNode json = body == null ? null : mapper.readTree(body);
            if (json != null && json.isObject()) return json;
        } catch (IOException e) {
            // not JSON: reported below
        }
        throw new ModelException(cfg.name() + " returned a non-JSON response (check baseUrl): " + StreamingCall.truncate(body));
    }

    /**
     * A local server cut off while writing a tool call often returns the raw call ({@code <tool_call>...}) as text.
     * Turn it back into a tool_use block so the loop reports it as a cut-off call instead of plain text.
     */
    private ArrayNode recoverCutTextCall(ArrayNode content, String text) {
        int at = PartialToolCall.openTextCall(text);
        if (at < 0) return content;
        String fragment = text.substring(at);
        String name = PartialToolCall.textCallName(fragment);
        if (name == null) return content;
        ArrayNode out = mapper.createArrayNode();
        String before = text.substring(0, at);
        if (!before.isBlank()) out.addObject().put("type", "text").put("text", before);
        ObjectNode tu = out.addObject();
        tu.put("type", "tool_use");
        tu.put("id", "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        tu.put("name", name);
        tu.putObject("input").put(PartialToolCall.RAW, fragment);
        return out;
    }

    private JsonNode parseArguments(JsonNode args) {
        if (args == null || args.isMissingNode() || args.isNull()) return mapper.createObjectNode();
        if (args.isObject()) return args;
        if (args.isTextual()) {
            String s = args.asText().trim();
            if (s.isEmpty()) return mapper.createObjectNode();
            try {
                JsonNode parsed = mapper.readTree(s);
                if (parsed != null && parsed.isObject()) return parsed;
                if (parsed != null && parsed.isTextual()) { // double-encoded
                    JsonNode again = mapper.readTree(parsed.asText());
                    if (again != null && again.isObject()) return again;
                }
            } catch (IOException ignored) {
                // fall through
            }
            ObjectNode raw = mapper.createObjectNode();
            raw.put(PartialToolCall.RAW, s);
            return raw;
        }
        return mapper.createObjectNode();
    }

    private static Usage parseUsage(JsonNode u) {
        if (u == null || !u.isObject()) return Usage.ZERO;
        long prompt = u.path("prompt_tokens").asLong(0);
        long completion = u.path("completion_tokens").asLong(0);
        long cached = u.path("prompt_tokens_details").path("cached_tokens").asLong(u.path("cached_tokens").asLong(0));
        cached = Math.min(cached, prompt);
        long reasoning = Math.min(completion,
                u.path("completion_tokens_details").path("reasoning_tokens").asLong(0));
        return new Usage(prompt - cached, completion, cached, 0, reasoning, 0, 0, 0);
    }

    // ---------------------------------------------------------------- transport

    /** Provider-specific reading of the responses; subclasses of gateway clients override it. */
    protected ResponseHooks hooks() {
        return ResponseHooks.NONE;
    }

    /** The connection settings this client was built with (subclasses only). */
    protected LlmSettings cfg() {
        return cfg;
    }

    /**
     * Last look at the request body of one call, after the standard translation; the caller's credentials are
     * bound ({@code auth} is null with the static key). Gateway clients add their own fields here.
     */
    protected void decorate(ObjectNode body, ModelRequest req, org.kendar.llm.harness.auth.AuthProvider auth) {
    }

    private HttpRequest request(String payload, org.kendar.llm.harness.auth.AuthProvider auth) {
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(cfg.baseUrl().replaceAll("/+$", "") + "/chat/completions"))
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
        } else if (cfg.apiKey() != null && !cfg.apiKey().isBlank()) {
            rb.header("authorization", "Bearer " + cfg.apiKey());
        }
        return rb.POST(HttpRequest.BodyPublishers.ofString(payload)).build();
    }

    private JsonNode send(ObjectNode body, CancelToken cancel, org.kendar.llm.harness.auth.AuthProvider auth) {
        String payload;
        try {
            payload = mapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new ModelException("Cannot serialize request", e);
        }
        return readJson(StreamingCall.send(http, () -> request(payload, auth), auth, cancel, cfg.maxRetries(), backoffBaseMs,
                st -> st == 429 || st >= 500, st -> cfg.name() + " API error " + st, cfg.name() + " API call failed: ",
                hooks()));
    }


}
