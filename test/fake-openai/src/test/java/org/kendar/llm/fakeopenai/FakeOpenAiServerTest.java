package org.kendar.llm.fakeopenai;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FakeOpenAiServerTest {
    static FakeOpenAiServer server;
    static HttpClient http = HttpClient.newHttpClient();

    @BeforeAll static void up() throws Exception { server = new FakeOpenAiServer(0, 0, List.of("fake-gpt", "other")).start(); }
    @AfterAll static void down() { server.stop(); }

    static HttpResponse<String> post(String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/v1/chat/completions"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static String req(String user, String extra) {
        return "{\"model\":\"fake-gpt\",\"messages\":[{\"role\":\"system\",\"content\":\"be nice\"},{\"role\":\"user\",\"content\":\"" + user + "\"}]" + extra + "}";
    }

    @Test void models() throws Exception {
        var r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/v1/models")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"id\":\"fake-gpt\"") && r.body().contains("\"id\":\"other\""));
    }

    @Test void nonStreamEchoesAndReportsUsage() throws Exception {
        var r = post(req("hello there", ""));
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"content\":\"FAKE-REPLY: hello there\""), r.body());
        assertTrue(r.body().contains("\"prompt_tokens\":"));
        assertTrue(r.body().contains("\"completion_tokens\":" + FakeOpenAiServer.tokens("FAKE-REPLY: hello there".length())));
    }

    @Test void deterministic() throws Exception {
        assertEquals(post(req("same", "")).body(), post(req("same", "")).body());
    }

    @Test void streamHasChunksUsageAndDone() throws Exception {
        var r = post(req("one two", ",\"stream\":true,\"stream_options\":{\"include_usage\":true}"));
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("\"delta\":{\"content\":\"one \"}"), r.body());
        assertTrue(r.body().contains("\"finish_reason\":\"stop\""));
        assertTrue(r.body().contains("\"choices\":[],\"usage\""), r.body());
        assertTrue(r.body().trim().endsWith("data: [DONE]"));
    }

    @Test void streamWithoutIncludeUsageHasNoUsage() throws Exception {
        var r = post(req("x", ",\"stream\":true"));
        assertFalse(r.body().contains("\"usage\""));
    }

    @Test void padInflatesCompletionTokens() throws Exception {
        var small = post(req("x", "")).body();
        var big = post(req("x [pad:400]", "")).body();
        assertTrue(small.contains("\"completion_tokens\":"));
        int n = Integer.parseInt(big.replaceAll("(?s).*\"completion_tokens\":(\\d+).*", "$1"));
        assertTrue(n > 400, big);
    }

    @Test void failMarkerReturnsStatus() throws Exception {
        var r = post(req("boom [fail:503]", ""));
        assertEquals(503, r.statusCode());
        assertTrue(r.body().contains("\"error\""));
    }

    @Test void contentArrayAndEscapes() {
        String b = "{\"messages\":[{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"a \\\"q\\\"\\nb\"}]}]}";
        assertEquals("a \"q\"\nb", FakeOpenAiServer.lastUserText(b));
    }

    @Test void lastUserWins() {
        String b = "{\"messages\":[{\"role\":\"user\",\"content\":\"first\"},{\"role\":\"assistant\",\"content\":\"mid\"},{\"role\":\"user\",\"content\":\"second\"}]}";
        assertEquals("second", FakeOpenAiServer.lastUserText(b));
    }

    @Test void hugeContentDoesNotOverflow() throws Exception {
        var r = post(req("y".repeat(200_000), ""));
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("FAKE-REPLY: yyy"));
        assertTrue(r.body().contains("\"prompt_tokens\":" + FakeOpenAiServer.tokens(200_000 + "be nice".length())), r.body());
    }

    @Test void getOnChatIs405() throws Exception {
        var r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/v1/chat/completions")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(405, r.statusCode());
    }
}
