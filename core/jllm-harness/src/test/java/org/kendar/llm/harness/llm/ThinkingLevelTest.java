package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.HarnessTestSupport.ScriptedModel;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolKind;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.text;

class ThinkingLevelTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private final Queue<String> bodies = new ConcurrentLinkedQueue<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int[] statuses = {200};

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            int n = calls.getAndIncrement();
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int st = statuses[Math.min(n, statuses.length - 1)];
            String ok = "{\"choices\":[{\"message\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}],\"usage\":{}}";
            byte[] out = (st == 200 ? ok : "{\"error\":\"unsupported reasoning_effort\"}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(st, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private JsonNode body(int i) throws Exception {
        return mapper.readTree(new ArrayList<>(bodies).get(i));
    }

    private ModelRequest req() {
        return new ModelRequest(null, "p", "", mapper.createArrayNode().add(mapper.createObjectNode()
                .put("role", "user").put("content", "q")), List.of(), 0);
    }

    private OpenAiCompatModelClient openAi(String name) {
        return openAi(name, "m");
    }
    
    private OpenAiCompatModelClient openAi(String name, String model) {
        return new OpenAiCompatModelClient(new LlmSettings(name, url() + "/v1", "k", model, 100, 0, 10, 300, false, false, false, 0, false),
                mapper, 1);
    }

    private HarnessTool tool() {
        return new HarnessTool() {
            public String name() { return "a"; }
            public String description() { return "d"; }
            public JsonNode inputSchema() { return mapper.createObjectNode().put("type", "object"); }
            public String group() { return "g"; }
            public ToolKind kind() { return ToolKind.READ_ONLY; }
            public String execute(ToolContext ctx, JsonNode input) { return ""; }
        };
    }

    @Test
    void parseIsCaseInsensitiveAndRejectsUnknown() {
        assertEquals(ThinkingLevel.HIGH, ThinkingLevel.parse("High"));
        assertNull(ThinkingLevel.parse(" "));
        assertThrows(IllegalArgumentException.class, () -> ThinkingLevel.parse("extreme"));
    }

    @Test
    void anthropicMapsLevelToBudgetAndMinimalIsOff() {
        AnthropicModelClient c = new AnthropicModelClient(budgetModel(), mapper);

        JsonNode low = c.buildBody(req().withThinkingLevel(ThinkingLevel.LOW));
        assertEquals("enabled", low.path("thinking").path("type").asText());
        assertEquals(2048, low.path("thinking").path("budget_tokens").asInt());
        assertTrue(low.path("max_tokens").asInt() >= 2048 + 1024);

        assertEquals(16384, c.buildBody(req().withThinkingLevel(ThinkingLevel.HIGH))
                .path("thinking").path("budget_tokens").asInt());
        assertFalse(c.buildBody(req().withThinkingLevel(ThinkingLevel.MINIMAL)).has("thinking"));
        assertFalse(c.buildBody(req()).has("thinking"));
    }

    @Test
    void levelOverridesTheConfiguredAnthropicBudget() {
        AnthropicSettings s = new AnthropicSettings("k", "https://x", "m", 2048, 0, "1h", 4096, 10, 300, false);
        AnthropicModelClient c = new AnthropicModelClient(s, mapper);
        assertEquals(4096, c.buildBody(req()).path("thinking").path("budget_tokens").asInt());
        assertEquals(8192, c.buildBody(req().withThinkingLevel(ThinkingLevel.MEDIUM))
                .path("thinking").path("budget_tokens").asInt());
        assertFalse(c.buildBody(req().withThinkingLevel(ThinkingLevel.MINIMAL)).has("thinking"));
    }

    @Test
    void forcedToolChoiceIsSuppressedWhenThinkingIsOn() {
        AnthropicModelClient c = new AnthropicModelClient(budgetModel(), mapper);
        ModelRequest r = new ModelRequest(null, "p", "", mapper.createArrayNode(), List.of(tool()), 0, "any", false)
                .withThinkingLevel(ThinkingLevel.MEDIUM);
        assertEquals("auto", c.buildBody(r).path("tool_choice").path("type").asText());
        assertEquals("any", c.buildBody(r.withThinkingLevel(ThinkingLevel.MINIMAL))
                .path("tool_choice").path("type").asText());
    }

    @Test
    void effortModelsThinkAlwaysSoForcedToolUseIsNeverSent() {
        AnthropicModelClient c = new AnthropicModelClient(AnthropicSettings.defaults("k"), mapper);
        ModelRequest r = new ModelRequest(null, "p", "", mapper.createArrayNode(), List.of(tool()), 0, "any", false);
        JsonNode body = c.buildBody(r.withThinkingLevel(ThinkingLevel.MINIMAL));
        assertEquals("auto", body.path("tool_choice").path("type").asText());
        assertEquals("low", body.path("output_config").path("effort").asText());
        assertFalse(body.has("thinking"), "budget_tokens is a 400 on these models");
    }

    /** A model before adaptive thinking: it takes a thinking budget. */
    private static AnthropicSettings budgetModel() {
        return new AnthropicSettings("k", "https://api.anthropic.com", "claude-haiku-4-5", 8192, 5, "1h", 0, 600, 300, true);
    }

    @Test
    void openAiCompatSendsReasoningEffortOnlyWhenALevelIsSet() {
        OpenAiCompatModelClient c = openAi("openai");
        assertFalse(c.buildBody(req()).has("reasoning_effort"));
        assertEquals("low", c.buildBody(req().withThinkingLevel(ThinkingLevel.LOW)).path("reasoning_effort").asText());
        assertEquals("high", c.buildBody(req().withThinkingLevel(ThinkingLevel.HIGH)).path("reasoning_effort").asText());
        assertEquals("minimal", c.buildBody(req().withThinkingLevel(ThinkingLevel.MINIMAL))
                .path("reasoning_effort").asText());
        assertEquals("none", openAi("ollama").buildBody(req().withThinkingLevel(ThinkingLevel.MINIMAL))
                .path("reasoning_effort").asText());
    }

    @Test
    void rejectedMinimalStepsDownToLowThenIsDropped() throws Exception {
        statuses = new int[]{400, 400, 200};
        openAi("openai").complete(req().withThinkingLevel(ThinkingLevel.MINIMAL));
        assertEquals(3, calls.get());
        assertEquals("minimal", body(0).path("reasoning_effort").asText());
        assertEquals("low", body(1).path("reasoning_effort").asText());
        assertFalse(body(2).has("reasoning_effort"));
    }

    @Test
    void rejectedEffortIsDroppedAndTheRunContinues() throws Exception {
        statuses = new int[]{400, 200};
        ModelResponse r = openAi("openai").complete(req().withThinkingLevel(ThinkingLevel.HIGH));
        assertEquals("hi", r.content().get(0).get("text").asText());
        assertFalse(body(1).has("reasoning_effort"));
    }

    @Test
    void qwenAndGemmaTurnThinkingOnThroughTheTemplateOnEveryServer() {
        for (String server : List.of("openai", "vllm", "llamacpp", "ollama", "qwen")) {
            for (String model : List.of("Qwen/Qwen3-32B", "qwen3:8b", "google/gemma-4-27b-it", "GEMMA4")) {
                for (ThinkingLevel level : List.of(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH)) {
                    JsonNode body = openAi(server, model).buildBody(req().withThinkingLevel(level));
                    assertTrue(body.path("chat_template_kwargs").path("enable_thinking").asBoolean(false), server + " " + model);
                    assertFalse(body.has("reasoning_effort"), server + " " + model);
                }
            }
        }
    }
    
    @Test
    void qwenTurnsThinkingOffThroughTheTemplateExceptOnOllama() {
        JsonNode vllm = openAi("vllm", "qwen3").buildBody(req().withThinkingLevel(ThinkingLevel.MINIMAL));
        assertFalse(vllm.path("chat_template_kwargs").path("enable_thinking").asBoolean(true));
        assertFalse(vllm.has("reasoning_effort"));
        JsonNode ollama = openAi("ollama", "qwen3").buildBody(req().withThinkingLevel(ThinkingLevel.MINIMAL));
        assertEquals("none", ollama.path("reasoning_effort").asText());
        assertFalse(ollama.has("chat_template_kwargs"));
    }
    
    @Test
    void otherModelsKeepTheReasoningEffortAndNoLevelSendsNothing() {
        for (String model : List.of("gpt-4.1", "deepseek-r1", "llama3.1")) {
            JsonNode body = openAi("openai", model).buildBody(req().withThinkingLevel(ThinkingLevel.HIGH));
            assertEquals("high", body.path("reasoning_effort").asText());
            assertFalse(body.has("chat_template_kwargs"));
        }
        JsonNode unset = openAi("vllm", "qwen3").buildBody(req());
        assertFalse(unset.has("reasoning_effort"));
        assertFalse(unset.has("chat_template_kwargs"));
    }
    
    @Test
    void precedenceIsRequestThenAgentThenProvider() {
        List<ThinkingLevel> seen = new ArrayList<>();
        ScriptedModel inner = new ScriptedModel();
        inner.handler = r -> {
            seen.add(r.thinkingLevel());
            return text("x");
        };
        // provider default LOW (inner), agent MEDIUM (outer)
        ModelClient c = new ThinkingModelClient(new ThinkingModelClient(inner, ThinkingLevel.LOW), ThinkingLevel.MEDIUM);
        ArrayNode m = mapper.createArrayNode();

        c.complete(new ModelRequest(null, "p", "", m, List.of(), 10));
        c.complete(new ModelRequest(null, "p", "", m, List.of(), 10).withThinkingLevel(ThinkingLevel.HIGH));
        new ThinkingModelClient(inner, ThinkingLevel.LOW).complete(new ModelRequest(null, "p", "", m, List.of(), 10));

        assertEquals(List.of(ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.LOW), seen);
    }

    @Test
    void helperCallsTurnThinkingOffOverTheDefault() throws Exception {
        new ThinkingModelClient(openAi("llamacpp"), ThinkingLevel.HIGH).simpleComplete(null, "s", "u", 16);
        assertFalse(body(0).has("reasoning_effort"), "the template rejects enable_thinking=false plus an effort");
        assertFalse(body(0).path("chat_template_kwargs").path("enable_thinking").asBoolean(true));

        openAi("openai").simpleComplete(null, "s", "u", 16);
        assertEquals("minimal", body(1).path("reasoning_effort").asText());
        assertFalse(body(1).has("chat_template_kwargs"), "only llama.cpp takes the template variable");
    }

    @Test
    void llamaCppAgentRequestsKeepTheTemplateDefault() {
        assertFalse(openAi("llamacpp").buildBody(req().withThinkingLevel(ThinkingLevel.LOW)).has("chat_template_kwargs"));
        assertFalse(openAi("llamacpp").buildBody(req()).has("chat_template_kwargs"));
    }

    @Test
    void helperReplyCutBeforeAnyTextIsRetriedOnceWithMoreTokens() {
        List<ModelRequest> seen = new ArrayList<>();
        ScriptedModel inner = new ScriptedModel();
        inner.handler = r -> {
            seen.add(r);
            if (seen.size() > 1) return text("ok");
            ArrayNode c = mapper.createArrayNode();
            c.addObject().put("type", "thinking").put("thinking", "long reasoning");
            return new ModelResponse(c, "max_tokens", new Usage(10, 256, 0, 0, 0, 0, 0, 0));
        };
        List<Usage> usage = new ArrayList<>();
        String answer = new ThinkingModelClient(inner, ThinkingLevel.LOW).simpleComplete(null, "s", "u", 256, usage::add);

        assertEquals("ok", answer);
        assertEquals(2, seen.size());
        assertEquals(256, seen.get(0).maxTokens());
        assertEquals(256 * SimpleCompletion.RETRY_FACTOR, seen.get(1).maxTokens());
        assertEquals(ThinkingLevel.MINIMAL, seen.get(1).thinkingLevel());
        assertEquals(2, usage.size(), "both requests are accounted");
    }

    @Test
    void helperReplyWithTextOrCutForOtherReasonsIsNotRetried() {
        AtomicInteger n = new AtomicInteger();
        ScriptedModel inner = new ScriptedModel();
        inner.handler = r -> {
            n.incrementAndGet();
            return new ModelResponse(mapper.createArrayNode(), "end_turn", new Usage(1, 1, 0, 0, 0, 0, 0, 0));
        };
        assertEquals("", new ThinkingModelClient(inner, ThinkingLevel.LOW).simpleComplete(null, "s", "u", 16));
        assertEquals(1, n.get());
    }

    @Test
    void providerCatalogAppliesTheProviderDefault() throws Exception {
        ProviderSettings p = new ProviderSettings("q", "llamacpp", url() + "/v1", null, "m", null, 0, null, null, null, null,
                null, null, null, null, ThinkingLevel.LOW, null, null, null, null, null, null, null, null, null, null, null);
        new ProviderCatalog(List.of(p), mapper, 4096, org.kendar.llm.harness.auth.OAuthCredentialResolver.none()).client("q").complete(req());
        assertEquals("low", body(0).path("reasoning_effort").asText());
    }
}
