package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.testui.UiRuntime;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code static/pluginBridge.js}: the page of a plugin reaches the API of that plugin and nothing else. The isolation of
 * the frame itself is the browser's and is not tested here.
 */
class UiPluginBridgeTest {

    /** A frame and a window that record; {@code ask} posts a message as the page of the plugin does. */
    private static final String BRIDGE = """
            const posted = [], calls = [], listeners = new Set();
            const frame = {contentWindow: {postMessage: (msg, target) => posted.push(msg)}};
            const win = {location: {origin: 'http://ui.test'},
              addEventListener: (t, fn) => listeners.add(fn), removeEventListener: (t, fn) => listeners.delete(fn)};
            const reply = (status, text, type = 'application/json') => ({status, ok: status < 400, headers: {get: () => type},
              text: async () => text, body: null});
            let answer = () => reply(200, '{"a":1}');
            const bridge = m.openBridge({id: 'probe', frame, win, theme: () => 'dark',
              fetch: async (url, opts) => { calls.push({url, method: opts.method, body: opts.body}); return answer(url); }});
            const rest = () => new Promise(r => setTimeout(r, 0));
            const ask = async (data, source = frame.contentWindow) => { listeners.forEach(fn => fn({source, data})); await rest(); };
            """;

    private final UiRuntime ui = new UiRuntime(new UiStub(), false);

    @AfterEach
    void close() {
        ui.close();
    }

    private String url(String path) throws Exception {
        return ui.call("pluginBridge.js", "m => { try { return m.pluginUrl('probe', " + new ObjectMapper().writeValueAsString(path)
                + ", 'http://ui.test'); } catch (e) { return 'refused: ' + e.message; } }").asString();
    }

    private JsonNode bridge(String body) {
        return ui.json("pluginBridge.js", "async m => { " + BRIDGE + body + " }");
    }

    @ParameterizedTest
    @CsvSource({"items,/api/plugins/probe/items", "/items/1?q=a,/api/plugins/probe/items/1?q=a",
            "a%20b,/api/plugins/probe/a%20b", "x?next=../y,/api/plugins/probe/x?next=../y"})
    void pathsStayBelowThePlugin(String path, String expected) throws Exception {
        assertEquals(expected, url(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../other", "a/../../other", "%2e%2e/other", "%252e%252e/other", "..%2fother", "a%2fb", "..;x/other", "a;b",
            "//evil.test", "/a//b", "http://evil.test", "javascript:x", "a\\b", "%5cb", "a#b", "a\nb", "a%00", "%c0%ae%c0%ae/x", "./a"})
    void pathsThatCouldMeanAnotherPlaceAreRefused(String path) throws Exception {
        assertTrue(url(path).startsWith("refused: "), path + " -> " + url(path));
    }

    @Test
    void aRequestIsAnsweredWithItsId() {
        JsonNode r = bridge("""
                await ask({type: 'jllm:request', id: 7, method: 'post', path: 'items', body: {n: 1}});
                return {calls, posted};""");
        assertEquals("[{\"url\":\"/api/plugins/probe/items\",\"method\":\"POST\",\"body\":\"{\\\"n\\\":1}\"}]", r.path("calls").toString());
        assertEquals("[{\"type\":\"jllm:response\",\"id\":7,\"status\":200,\"body\":{\"a\":1}}]", r.path("posted").toString());
    }

    @Test
    void otherSendersAndMessagesAreIgnored() {
        JsonNode r = bridge("""
                await ask({type: 'jllm:request', id: 1, path: 'items'}, {});
                await ask({type: 'other', id: 1, path: 'items'});
                await ask({type: 'jllm:request', path: 'items'});
                await ask('text');
                return {calls, posted};""");
        assertEquals("{\"calls\":[],\"posted\":[]}", r.toString());
    }

    @Test
    void refusedRequestsNeverReachTheServer() {
        JsonNode r = bridge("""
                await ask({type: 'jllm:request', id: 1, path: '../../me'});
                await ask({type: 'jllm:request', id: 2, method: 'TRACE', path: 'items'});
                return {calls, status: posted.map(p => p.status)};""");
        assertEquals("{\"calls\":[],\"status\":[400,400]}", r.toString());
    }

    @Test
    void afterStopNothingIsAnsweredOrPosted() {
        JsonNode r = bridge("""
                bridge.stop();
                await ask({type: 'jllm:request', id: 1, path: 'items'});
                bridge.start();
                bridge.sendTheme();
                await rest();
                return {calls, posted};""");
        assertEquals("{\"calls\":[],\"posted\":[]}", r.toString());
    }

    @Test
    void aSignedOutEventStreamIsNotAskedAgainABrokenOneIs() {
        assertEquals(1, bridge("answer = () => reply(401, ''); bridge.start(); await rest(); globalThis.calls = calls; return calls.length;").asInt());
        ui.advance(10_000);
        assertEquals(1, ui.json("pluginBridge.js", "() => globalThis.calls.length").asInt());

        bridge("answer = () => reply(503, ''); bridge.start(); await rest(); globalThis.calls = calls; return null;");
        ui.advance(3_000);
        assertEquals(2, ui.json("pluginBridge.js", "() => globalThis.calls.length").asInt());
    }

    @Test
    void eventsAreParsedAcrossPieces() {
        JsonNode r = ui.json("pluginBridge.js", """
                m => {
                  const out = [];
                  const feed = m.sseParser((name, data) => out.push([name, data]));
                  [': hi\\n\\n', 'event: no', 'te\\nda', 'ta: a\\r', '\\ndata: b\\n', '\\n', 'data:c\\n\\n'].forEach(feed);
                  return out;
                }""");
        assertEquals("[[\"note\",\"a\\nb\"],[\"message\",\"c\"]]", r.toString());
    }

    @Test
    void theThemeFollowsTheBackground() {
        assertEquals("dark", ui.call("pluginBridge.js", "m => m.themeOf('rgb(20, 20, 30)')").asString());
        assertEquals("light", ui.call("pluginBridge.js", "m => m.themeOf('rgb(250, 250, 250)')").asString());
    }
}
