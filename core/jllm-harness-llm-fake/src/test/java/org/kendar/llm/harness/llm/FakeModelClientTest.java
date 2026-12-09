package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.SimpleTool;
import org.kendar.llm.harness.tools.ToolKind;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.*;

class FakeModelClientTest {
    private static final ObjectMapper M = new ObjectMapper();

    private FakeModelClient client;
    private ArrayNode messages;
    private List<HarnessTool> tools;

    @BeforeEach
    void setUp() throws Exception {
        client = new FakeModelClient(0, M);
        messages = M.createArrayNode();
        tools = new ArrayList<>();
        tools.add(tool("read_file", "Reads a file", "Files", M.readTree("""
                {"type":"object","properties":{
                  "path":{"type":"string","description":"the path"},
                  "limit":{"type":"integer","description":"max lines"},
                  "mode":{"type":"string","enum":["a","b"]},
                  "flag":{"type":"boolean"},
                  "opts":{"type":"object"}},
                 "required":["path"]}""")));
        tools.add(tool("write_file", "x".repeat(100), "Files", M.createObjectNode().put("type", "object")));
        tools.add(tool("mcp__srv__ping", "Pings", "Mcp/srv", M.createObjectNode().put("type", "object")));
        tools.add(tool("shop__listOrders", "Lists orders", "Rest/shop", M.createObjectNode().put("type", "object")));
    }

    private static HarnessTool tool(String name, String desc, String group, JsonNode schema) {
        return new SimpleTool(name, desc, schema, group, ToolKind.OTHER, (c, i) -> "ok");
    }

    /** Sends a user text turn, returns the reply text and records the exchange in the conversation. */
    private String say(String text) {
        messages.addObject().put("role", "user").put("content", text);
        ModelResponse r = client.complete(request());
        messages.addObject().put("role", "assistant").set("content", r.content());
        return text(r);
    }

    private ModelRequest request() {
        return new ModelRequest("c0", "sys", null, messages.deepCopy(), tools, 1000);
    }

    private static String text(ModelResponse r) {
        StringBuilder sb = new StringBuilder();
        r.content().forEach(b -> {
            if ("text".equals(b.path("type").asText())) sb.append(b.path("text").asText());
        });
        return sb.toString();
    }

    private ModelResponse sayRaw(String text) {
        messages.addObject().put("role", "user").put("content", text);
        ModelResponse r = client.complete(request());
        messages.addObject().put("role", "assistant").set("content", r.content());
        return r;
    }

    private String toolResult(ModelResponse call, String content) {
        String id = call.content().get(0).path("id").asText();
        var m = messages.addObject();
        m.put("role", "user");
        m.putArray("content").addObject().put("type", "tool_result").put("tool_use_id", id).put("content", content);
        ModelResponse r = client.complete(request());
        messages.addObject().put("role", "assistant").set("content", r.content());
        return text(r);
    }

    // ---- registration, echo, commands

    @Test
    void providerIsRegistered() {
        boolean found = false;
        for (ModelClientProvider p : ServiceLoader.load(ModelClientProvider.class)) {
            if (p instanceof FakeModelClientProvider) {
                found = true;
                assertTrue(p.supports("fake"));
                assertFalse(p.supports("anthropic"));
            }
        }
        assertTrue(found);
    }

    @Test
    void echoesInputAndEmpty() {
        assertEquals("echo hello", say("hello"));
        assertEquals("echo ", say(""));
    }

    @Test
    void unknownCommandAndHelpGiveTheHelpText() {
        assertEquals(FakeScript.HELP, say("!nope"));
        assertEquals(FakeScript.HELP, say("!HELP"));
        assertTrue(FakeScript.HELP.contains("!cannedlist"));
    }

    // ---- list

    @Test
    void listGroupsByOriginAndTrims() {
        String all = say("!LIST");
        assertEquals(all, say("!list all"));
        assertTrue(all.contains("Tools:\nread_file — Reads a file"));
        assertTrue(all.contains("MCP:\nsrv/ping — Pings"));
        assertTrue(all.contains("APIs:\nshop__listOrders — Lists orders"));
        String trimmed = "write_file — " + "x".repeat(79) + "…";
        assertTrue(all.contains(trimmed), all);
    }

    @Test
    void listFiltersCaseInsensitively() {
        assertEquals("Tools:\nread_file — Reads a file", say("!list tools READ"));
        assertEquals("MCP:\n(none)", say("!list mcp zzz"));
        assertEquals("APIs:\nshop__listOrders — Lists orders", say("!list apis order"));
    }

    // ---- use

    @Test
    void useAsksEveryParameterAndEmitsToolUse() {
        assertEquals("path (string, required) — the path", say("!use read_file"));
        assertEquals("limit (integer) — max lines", say("a.txt"));
        assertEquals("mode (string)\nvalues: a, b", say("5"));
        assertEquals("flag (boolean)", say("!null"));
        assertEquals("opts (object)", say("TRUE"));
        ModelResponse call = sayRaw("{\"k\": [1, 2]}");
        assertEquals("tool_use", call.stopReason());
        JsonNode use = call.content().get(0);
        assertEquals("tool_use", use.path("type").asText());
        assertEquals("read_file", use.path("name").asText());
        JsonNode in = use.path("input");
        assertEquals("a.txt", in.path("path").asText());
        assertEquals(5, in.path("limit").asInt());
        assertTrue(in.path("limit").isNumber());
        assertTrue(in.path("mode").isNull());
        assertTrue(in.path("flag").asBoolean());
        assertEquals(2, in.path("opts").path("k").size());
        assertEquals("the file content", toolResult(call, "the file content"));
        assertEquals("echo next", say("next"));
    }

    @Test
    void useNonNumberStaysAString() {
        say("!use read_file");
        say("p");
        say("abc");
        say("a");
        say("maybe");
        ModelResponse call = sayRaw("[1");
        JsonNode in = call.content().get(0).path("input");
        assertEquals("abc", in.path("limit").asText());
        assertEquals("maybe", in.path("flag").asText());
        assertEquals("[1", in.path("opts").asText());
    }

    @Test
    void useDenialPassesThrough() {
        say("!use shop__listOrders");
        ModelResponse call = lastCall();
        assertEquals("Denied by policy", toolResult(call, "Denied by policy"));
    }

    private ModelResponse lastCall() {
        ArrayNode content = (ArrayNode) messages.get(messages.size() - 1).path("content");
        return new ModelResponse(content, "tool_use", Usage.ZERO);
    }

    @Test
    void useCancel() {
        say("!use read_file");
        assertEquals("Cancelled", say("!cancel"));
        assertEquals("echo x", say("x"));
    }

    @Test
    void useResolvesToolBeforeMcpBeforeApiAndReportsUnknown() {
        tools.add(tool("ping", "t", "G", M.createObjectNode().put("type", "object")));
        ModelResponse call = sayRaw("!use ping");
        assertEquals("ping", call.content().get(0).path("name").asText());
        toolResult(call, "r");
        call = sayRaw("!use srv/ping");
        assertEquals("mcp__srv__ping", call.content().get(0).path("name").asText());
        toolResult(call, "r");
        assertEquals("Unknown tool/mcp/api: nothing\nUse !list to see what is available.", say("!use nothing"));
    }

    // ---- canned

    @Test
    void cannedListPlaysInOrderThenFallsBack() {
        assertEquals("one", say("!cannedlist [\"one\", \"two\", {\"text\":\"three\"}]"));
        assertEquals("two", say("anything"));
        assertEquals("three", say("again"));
        assertEquals("echo done", say("done"));
    }

    @Test
    void cannedListReplacesAndRejectsInvalidJson() {
        say("!cannedlist [\"a\", \"b\"]");
        assertTrue(say("!cannedlist nope").startsWith("Invalid JSON"));
        assertTrue(say("!cannedlist {\"a\":1}").startsWith("Invalid JSON"));
        assertEquals("b", say("x"));
        assertEquals("n1", say("!cannedlist [\"n1\", \"n2\"]"));
        assertEquals("n2", say("x"));
        assertEquals("echo x", say("x"));
    }

    @Test
    void cannedBuilder() {
        assertEquals("Next canned response", say("!canned"));
        assertEquals("Next canned response", say("first"));
        assertEquals("Next canned response", say("{\"text\":\"second\"}"));
        assertEquals("Canned responses set: 2", say("!CANNED END"));
        assertEquals("first", say("go"));
        assertEquals("second", say("go"));
        assertEquals("echo go", say("go"));
    }

    @Test
    void cannedEmptyEndAndClear() {
        say("!cannedlist [\"keep\"]");
        say("!cannedlist [\"keep\", \"x\"]");
        say("!canned");
        assertEquals("No canned responses entered", say("!canned end"));
        assertEquals("x", say("go"));
        say("!cannedlist [\"a\", \"b\"]");
        say("!canned clear");
        assertEquals("echo go", say("go"));
    }

    @Test
    void cannedObjectWithToolUses() {
        say("!cannedlist [{\"text\":\"calling\",\"toolUses\":[{\"name\":\"read_file\",\"input\":{\"path\":\"a\"}}]}, \"after\"]");
        // the reply to the command is the first entry, so replay it as a tool call
        ModelResponse call = lastCall2();
        assertEquals("tool_use", call.stopReason());
        assertEquals("calling", call.content().get(0).path("text").asText());
        assertEquals("read_file", call.content().get(1).path("name").asText());
        assertEquals("a", call.content().get(1).path("input").path("path").asText());
        var m = messages.addObject();
        m.put("role", "user");
        m.putArray("content").addObject().put("type", "tool_result").put("tool_use_id", "x").put("content", "r");
        assertEquals("after", text(client.complete(request())));
    }

    private ModelResponse lastCall2() {
        ArrayNode content = (ArrayNode) messages.get(messages.size() - 1).path("content");
        String stop = content.size() > 1 ? "tool_use" : "end_turn";
        return new ModelResponse(content, stop, Usage.ZERO);
    }

    @Test
    void cannedStopReasonAndError() {
        ModelResponse r = sayRaw("!cannedlist [{\"text\":\"cut\",\"stopReason\":\"max_tokens\"},"
                + "{\"error\":{\"status\":429,\"message\":\"rate limited\"}}]");
        assertEquals("max_tokens", r.stopReason());
        messages.addObject().put("role", "user").put("content", "go");
        ModelException e = assertThrows(ModelException.class, () -> client.complete(request()));
        assertTrue(e.getMessage().contains("429"));
        assertTrue(e.getMessage().contains("rate limited"));
        // the failed call consumed the entry; the retry gets the normal behaviour
        assertEquals("echo go", text(client.complete(request())));
    }

    @Test
    void simpleCompleteEchoesAndConsumesTheQueue() {
        assertEquals("echo hi", client.simpleComplete("c0", "s", "hi", 10));
        say("!cannedlist [\"c1\", \"c2\"]");
        assertEquals("c2", client.simpleComplete("c0", "s", "anything", 10));
    }

    // ---- state

    @Test
    void stateIsRebuiltFromTheConversationByAFreshClient() {
        say("!cannedlist [\"a\", \"b\", \"c\"]");
        assertEquals("b", say("x"));
        FakeModelClient resumed = new FakeModelClient(0, M);
        messages.addObject().put("role", "user").put("content", "y");
        assertEquals("c", text(resumed.complete(request())));
    }

    @Test
    void useFlowSurvivesResume() {
        say("!use read_file");
        FakeModelClient resumed = new FakeModelClient(0, M);
        messages.addObject().put("role", "user").put("content", "a.txt");
        assertEquals("limit (integer) — max lines", text(resumed.complete(request())));
    }

    // ---- latency, chats

    @Test
    void latencyCommandShowsAndSets() {
        assertEquals("Latency: 0 ms", say("!latency"));
        assertEquals("Latency set to 7 ms", say("!LATENCY 7"));
        assertEquals("Latency: 7 ms", say("!latency"));
        assertTrue(say("!latency abc").startsWith("Invalid latency: abc"));
        assertTrue(say("!latency -3").startsWith("Invalid latency: -3"));
        assertTrue(say("!latency 1.5").startsWith("Invalid latency"));
        assertEquals("Latency: 7 ms", say("!latency"));
        assertTrue(FakeScript.HELP.contains("!latency"));
    }

    @Test
    void latencyCommandOverridesTheSettingAtRuntime() {
        FakeModelClient slow = new FakeModelClient(60_000, M);
        messages.addObject().put("role", "user").put("content", "!latency 0");
        long t0 = System.nanoTime();
        // the reply to the command itself already uses the new value
        slow.complete(request());
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5_000);
    }

    private String sayIn(String chat, String text) {
        ArrayNode m = M.createArrayNode();
        m.addObject().put("role", "user").put("content", text);
        return text(client.complete(new ModelRequest(chat, "sys", null, m, tools, 1000)));
    }

    @Test
    void chatsDoNotShareState() {
        assertEquals("a1", sayIn("A", "!cannedlist [\"a1\", \"a2\"]"));
        assertEquals("echo x", sayIn("B", "x"));
        assertEquals("Latency set to 5 ms", sayIn("B", "!latency 5"));
        assertEquals("Latency: 0 ms", sayIn("A", "!latency"));
        assertEquals("a2", sayIn("A", "x"));
    }

    @Test
    void chatlessCallsHaveTheirOwnBucket() {
        assertEquals("n1", client.simpleComplete(null, "s", "!cannedlist [\"n1\", \"n2\"]", 10));
        assertEquals("echo x", sayIn("A", "x"));
        assertEquals("n2", client.simpleComplete(null, "s", "x", 10));
        assertEquals("Latency set to 9 ms", client.simpleComplete(null, "s", "!latency 9", 10));
        assertEquals("Latency: 0 ms", sayIn("A", "!latency"));
    }

    // ---- streaming, usage, cancel

    @Test
    void streamsWordChunksAndEstimatesUsage() {
        messages.addObject().put("role", "user").put("content", "one two three");
        List<String> chunks = new ArrayList<>();
        ModelResponse r = client.stream(request(), CancelToken.NONE, new StreamListener() {
            @Override
            public void onText(int block, String delta) {
                assertEquals(0, block);
                chunks.add(delta);
            }
        });
        assertEquals(List.of("echo", " one", " two", " three"), chunks);
        assertEquals("echo one two three", text(r));
        assertEquals((3 + messages.toString().length()) / 4, r.usage().inputTokens());
        assertEquals("echo one two three".length() / 4, r.usage().outputTokens());
    }

    @Test
    void streamsToolCalls() {
        say("!use write_file");
        List<String> calls = new ArrayList<>();
        ModelResponse r = client.stream(request(), CancelToken.NONE, new StreamListener() {
            @Override
            public void onToolCall(int block, String id, String name, String args) {
                calls.add(name + args);
            }
        });
        assertEquals("write_file", r.content().get(0).path("name").asText());
        assertEquals(List.of("write_file{}"), calls);
    }

    @Test
    void cancelledTokenAborts() {
        CancelToken t = new CancelToken();
        t.cancel();
        messages.addObject().put("role", "user").put("content", "x");
        assertThrows(ModelCancelledException.class, () -> client.complete(request(), t));
    }

    @Test
    void latencyDelaysTheReplyAndCancelWakesIt() {
        FakeModelClient slow = new FakeModelClient(60_000, M);
        CancelToken t = new CancelToken();
        messages.addObject().put("role", "user").put("content", "x");
        Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
                // test helper
            }
            t.cancel();
        });
        assertThrows(ModelCancelledException.class, () -> slow.complete(request(), t));
    }
}
