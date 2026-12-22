package org.kendar.llm.harness.llm.testing;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A scripted HTTP endpoint for model client tests: answers every POST to {@code path} with the next status of the
 * script (the last one repeats) and, for 200, the configured body. Records each request body and credential header.
 */
public final class FakeLlmServer implements AutoCloseable {

    private final HttpServer server;
    private final Queue<String> bodies = new ConcurrentLinkedQueue<>();
    private final Queue<String> authorizations = new ConcurrentLinkedQueue<>();
    private final Queue<String> apiKeys = new ConcurrentLinkedQueue<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int[] statuses = {200};
    private volatile String okBody = "{}";
    private volatile String contentType = "application/json";
    private volatile String errorBody = "{\"error\":\"boom\"}";
    private final java.util.Map<String, String> responseHeaders = new java.util.concurrent.ConcurrentHashMap<>();

    public FakeLlmServer(String path) {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext(path, ex -> {
            int n = calls.getAndIncrement();
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorizations.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            String key = ex.getRequestHeaders().getFirst("x-api-key");
            if (key == null) key = ex.getRequestHeaders().getFirst("x-goog-api-key");
            apiKeys.add(String.valueOf(key));
            int st = statuses[Math.min(n, statuses.length - 1)];
            byte[] out = (st == 200 ? okBody : errorBody).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", st == 200 ? contentType : "application/json");
            responseHeaders.forEach((k, v) -> ex.getResponseHeaders().add(k, v));
            ex.sendResponseHeaders(st, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    /** Status codes to answer with, in order; the last one repeats. */
    public FakeLlmServer statuses(int... statuses) {
        this.statuses = statuses;
        return this;
    }

    public FakeLlmServer okBody(String body) {
        this.okBody = body;
        return this;
    }

    /** Body of the non-200 answers (default {@code {"error":"boom"}}). */
    public FakeLlmServer errorBody(String body) {
        this.errorBody = body;
        return this;
    }

    /** A header added to every answer. */
    public FakeLlmServer responseHeader(String name, String value) {
        responseHeaders.put(name, value);
        return this;
    }

    public FakeLlmServer contentType(String contentType) {
        this.contentType = contentType;
        return this;
    }

    public int port() {
        return server.getAddress().getPort();
    }

    /** {@code http://127.0.0.1:<port>}. */
    public String url() {
        return "http://127.0.0.1:" + port();
    }

    public int calls() {
        return calls.get();
    }

    public List<String> requestBodies() {
        return List.copyOf(bodies);
    }

    public List<String> authorizationHeaders() {
        return List.copyOf(authorizations);
    }

    public List<String> apiKeyHeaders() {
        return List.copyOf(apiKeys);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
