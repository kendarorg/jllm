package org.kendar.llm.setup;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.kendar.llm.setup.api.SetupApi;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;
import java.util.regex.Pattern;

public final class SetupServer implements AutoCloseable {

    public static final String TOKEN_HEADER = "X-Setup-Token";

    private static final int MAX_BODY_BYTES = 1024 * 1024;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT");
    private static final Pattern STATIC_NAME = Pattern.compile("[A-Za-z0-9._-]+");
    private static final String UNAUTHORIZED_BODY = "{\"error\":\"unauthorized\"}";
    private static final String NOT_FOUND_BODY = "{\"error\":\"not found\"}";

    private final HttpServer server;
    private final byte[] token;
    private final Set<String> allowedHosts;
    private final SetupApi api;

    public SetupServer(String token, int port, SetupApi api) throws IOException {
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.api = api;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        this.allowedHosts = Set.of(
                "127.0.0.1:" + server.getAddress().getPort(),
                "localhost:" + server.getAddress().getPort());
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String host = exchange.getRequestHeaders().getFirst("Host");
            String method = exchange.getRequestMethod();
            if (host == null || !allowedHosts.contains(host)) {
                send(exchange, 403, "text/plain; charset=utf-8", "Forbidden host".getBytes(StandardCharsets.UTF_8));
            } else if (!METHODS.contains(method)) {
                send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed".getBytes(StandardCharsets.UTF_8));
            } else {
                byte[] raw = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
                if (raw.length > MAX_BODY_BYTES) {
                    send(exchange, 413, "text/plain; charset=utf-8", "Request body too large".getBytes(StandardCharsets.UTF_8));
                } else {
                    route(exchange, method, new String(raw, StandardCharsets.UTF_8));
                }
            }
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange, String method, String body) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.startsWith("/api/")) {
            serveApi(exchange, method, path, body);
        } else if (!"GET".equals(method)) {
            send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed".getBytes(StandardCharsets.UTF_8));
        } else if ("/".equals(path)) {
            serveResource(exchange, "index.html");
        } else if (path.startsWith("/static/")) {
            serveStatic(exchange, path.substring("/static/".length()));
        } else {
            sendJson(exchange, 404, NOT_FOUND_BODY);
        }
    }

    private void serveApi(HttpExchange exchange, String method, String path, String body) throws IOException {
        if (!tokenMatches(exchange)) {
            sendJson(exchange, 401, UNAUTHORIZED_BODY);
            return;
        }
        SetupApi.Response response = api.handle(method, path, body);
        sendJson(exchange, response.status(), response.body());
    }

    private void serveStatic(HttpExchange exchange, String name) throws IOException {
        if (name.startsWith(".") || !STATIC_NAME.matcher(name).matches()) {
            sendJson(exchange, 404, NOT_FOUND_BODY);
        } else {
            serveResource(exchange, name);
        }
    }

    private void serveResource(HttpExchange exchange, String name) throws IOException {
        try (InputStream in = SetupServer.class.getResourceAsStream("/static/" + name)) {
            if (in == null) {
                sendJson(exchange, 404, NOT_FOUND_BODY);
            } else {
                send(exchange, 200, contentType(name), in.readAllBytes());
            }
        }
    }

    private boolean tokenMatches(HttpExchange exchange) {
        String given = exchange.getRequestHeaders().getFirst(TOKEN_HEADER);
        return given != null && MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8));
    }

    private static String contentType(String name) {
        if (name.endsWith(".html")) {
            return "text/html; charset=utf-8";
        }
        if (name.endsWith(".js")) {
            return "text/javascript; charset=utf-8";
        }
        if (name.endsWith(".css")) {
            return "text/css; charset=utf-8";
        }
        return "application/octet-stream";
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
