package org.kendar.llm.setup;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.setup.api.SetupApi;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SetupServerTest {

    private static final String TOKEN = "test-token";

    @TempDir
    Path dir;

    private SetupServer server;
    private HttpClient client;

    @BeforeEach
    void start() throws IOException {
        DraftService drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir, dir.resolve("home"), Clock.systemUTC());
        server = new SetupServer(TOKEN, 0, new SetupApi(drafts));
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void indexIsServedWithoutToken() throws Exception {
        HttpResponse<String> response = get("/", null);

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
    }

    @Test
    void healthAcceptsCorrectToken() throws Exception {
        HttpResponse<String> response = get("/api/health", TOKEN);

        assertEquals(200, response.statusCode());
        assertEquals("{\"status\":\"ok\"}", response.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/health", "/api/unknown"})
    void apiWithoutTokenIsRejected(String path) throws Exception {
        assertEquals(401, get(path, null).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/health", "/api/unknown"})
    void apiWithWrongTokenIsRejected(String path) throws Exception {
        assertEquals(401, get(path, "not-the-token").statusCode());
    }

    @Test
    void unknownStaticFileIsNotFound() throws Exception {
        assertEquals(404, get("/static/missing.js", null).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/static/.hidden", "/static/..%2FSetupServer.class", "/static/a%2Fb.js"})
    void staticPathsOutsideTheStaticFolderAreNotFound(String path) throws Exception {
        assertEquals(404, rawStatus(path, "127.0.0.1:" + server.port()));
    }

    @Test
    void requestWithUnknownHostIsForbidden() throws Exception {
        assertEquals(403, rawStatus("/", "evil.example"));
    }

    @Test
    void requestWithoutHostIsForbidden() throws Exception {
        assertEquals(403, rawStatusWithoutHost("/"));
    }

    @Test
    void localhostHostIsAllowed() throws Exception {
        assertEquals(200, rawStatus("/", "localhost:" + server.port()));
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path));
        if (token != null) {
            builder.header(SetupServer.TOKEN_HEADER, token);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private int rawStatus(String path, String host) throws IOException {
        return rawStatus("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n");
    }

    private int rawStatusWithoutHost(String path) throws IOException {
        return rawStatus("GET " + path + " HTTP/1.0\r\nConnection: close\r\n\r\n");
    }

    private int rawStatus(String request) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }
}
