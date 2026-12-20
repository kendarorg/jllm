package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** A stateful stand-in for the management API of a LiteLLM proxy. */
final class FakeLiteLlmAdmin implements AutoCloseable {
    static final String MASTER = "sk-master-secret";
    private static final ObjectMapper M = new ObjectMapper();

    private final HttpServer server;
    /** alias to its key */
    final Map<String, String> keysByAlias = new ConcurrentHashMap<>();
    /** key to its last limits body */
    final Map<String, JsonNode> bodies = new ConcurrentHashMap<>();
    final List<String> requests = new CopyOnWriteArrayList<>();
    volatile int failStatus;
    /** a generate answers 400 with this body even for a free alias (an error that is not an alias conflict) */
    volatile String generateRefusal;
    /** status of /key/list when not 0 */
    volatile int listStatus;
    /** the text of the alias-conflict error of generate */
    volatile String conflictText = "Unique key aliases across all keys are required";
    private int counter;

    FakeLiteLlmAdmin() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(ex.getRequestMethod() + " " + path);
            int status = 200;
            String out;
            if (!("Bearer " + MASTER).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                status = 401;
                out = "{\"error\":{\"message\":\"bad master key\"}}";
            } else if (failStatus != 0) {
                status = failStatus;
                out = "{\"error\":{\"message\":\"boom for Bearer " + MASTER + "\"}}";
            } else {
                JsonNode b = raw.isBlank() ? M.createObjectNode() : M.readTree(raw);
                switch (path) {
                    case "/key/generate" -> {
                        String alias = b.path("key_alias").asText();
                        if (generateRefusal != null) {
                            status = 400;
                            out = generateRefusal;
                        } else if (keysByAlias.containsKey(alias)) {
                            status = 400;
                            out = "{\"error\":{\"message\":\"" + conflictText + "\"}}";
                        } else {
                            String key = "sk-user-" + (++counter);
                            keysByAlias.put(alias, key);
                            bodies.put(key, b);
                            out = "{\"key\":\"" + key + "\",\"key_alias\":\"" + alias + "\"}";
                        }
                    }
                    case "/key/update" -> {
                        String key = b.path("key").asText();
                        if (!bodies.containsKey(key)) {
                            status = 401;
                            out = "{\"error\":{\"message\":\"Invalid key\"}}";
                        } else {
                            bodies.put(key, b);
                            out = "{}";
                        }
                    }
                    case "/key/delete" -> {
                        for (JsonNode a : b.path("key_aliases")) {
                            String key = keysByAlias.remove(a.asText());
                            if (key != null) bodies.remove(key);
                        }
                        out = "{}";
                    }
                    case "/key/list" -> {
                        if (listStatus != 0) status = listStatus;
                        String q = ex.getRequestURI().getQuery();
                        String alias = java.net.URLDecoder.decode(q.replaceAll(".*key_alias=([^&]*).*", "$1"), StandardCharsets.UTF_8);
                        // like the proxy: with a filter only that alias; one key object per alias
                        out = keysByAlias.containsKey(alias)
                                ? "{\"keys\":[{\"key_alias\":\"" + alias + "\",\"token\":\"hash\"}],\"total_count\":1}"
                                : "{\"keys\":[],\"total_count\":0}";
                    }
                    case "/user/info" -> {
                        String uid = ex.getRequestURI().getQuery().replace("user_id=", "");
                        if (!keysByAlias.containsKey(uid)) {
                            status = 404;
                            out = "{\"error\":{\"message\":\"User not found\"}}";
                        } else {
                            out = "{\"user_info\":{\"spend\":1.5},\"keys\":[{\"key_alias\":\"" + uid
                                    + "\",\"spend\":2.25,\"max_budget\":10.0,"
                                    + "\"budget_reset_at\":\"2026-12-31T00:00:00Z\"}]}";
                        }
                    }
                    default -> {
                        status = 404;
                        out = "{}";
                    }
                }
            }
            byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
