package org.kendar.llm.harness.integration.testing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A streamable-HTTP MCP server on a local port: {@code initialize} opens a session ({@code Mcp-Session-Id}), then
 * {@code tools/list} (tool {@code echo}) and {@code tools/call} (text {@code hi}) answer in that session; an unknown
 * session gets 404, as a restarted server would answer.
 */
public final class HttpFakeMcpServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer server;
    private final Set<String> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicInteger initializes = new AtomicInteger();

    public HttpFakeMcpServer() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/mcp", this::handle);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    /** How many sessions were opened. */
    public int initializes() {
        return initializes.get();
    }

    /** Forgets every session: the next call of a client gets 404. */
    public void dropSessions() {
        sessions.clear();
    }

    private void handle(HttpExchange ex) throws IOException {
        JsonNode req = MAPPER.readTree(ex.getRequestBody());
        String method = req.path("method").asText();
        String id = req.path("id").toString();
        String session = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        if (method.equals("initialize")) {
            String s = "s" + initializes.incrementAndGet();
            sessions.add(s);
            ex.getResponseHeaders().add("Mcp-Session-Id", s);
            reply(ex, 200, json(id, "{}"));
        } else if (session == null || !sessions.contains(session)) {
            reply(ex, 404, "unknown session");
        } else if (method.startsWith("notifications/")) {
            reply(ex, 202, "");
        } else if (method.equals("tools/list")) {
            reply(ex, 200, json(id, "{\"tools\":[{\"name\":\"echo\",\"description\":\"Echo\","
                    + "\"inputSchema\":{\"type\":\"object\"}}]}"));
        } else {
            reply(ex, 200, json(id, "{\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}"));
        }
    }

    private static String json(String id, String result) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}";
    }

    private static void reply(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", code == 200 ? "application/json" : "text/plain");
        ex.sendResponseHeaders(code, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) ex.getResponseBody().write(bytes);
        ex.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
