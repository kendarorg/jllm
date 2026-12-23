package org.kendar.llm.evalrunner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.bench.BenchCatalog;
import org.kendar.llm.evalrunner.job.JobManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunnerServerTest {

    @TempDir
    Path root;

    private RunnerServer server() throws IOException {
        Files.createDirectories(root.resolve("eval"));
        Files.writeString(root.resolve("eval/README.md"), "# eval");
        Workspace workspace = new Workspace(root);
        RunnerApi api = new RunnerApi(workspace, BenchCatalog.load(), new RunnerSettings(root.resolve("settings.json")),
                new JobManager(workspace.logDir(), Clock.systemUTC()), new Checks(workspace), Map.of(), Clock.systemUTC());
        return new RunnerServer("tok", 0, api);
    }

    private static HttpResponse<String> get(int port, String path, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) {
            request.header(RunnerServer.TOKEN_HEADER, token);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void apiNeedsTheToken() throws Exception {
        try (RunnerServer server = server()) {
            assertEquals(401, get(server.port(), "/api/health", null).statusCode());
            assertEquals(401, get(server.port(), "/api/health", "nope").statusCode());
            assertEquals(200, get(server.port(), "/api/health", "tok").statusCode());
            assertEquals(200, get(server.port(), "/", null).statusCode());
            assertEquals(404, get(server.port(), "/static/..%2Fbenches.json", null).statusCode());
        }
    }

    @Test
    void presetFilesAreGlobalPresetsWithoutKeys() throws Exception {
        Files.createDirectories(root.resolve("eval/presets"));
        Files.writeString(root.resolve("eval/presets/p.env"), "# comment\nTARGET_MODEL=m\nANTHROPIC_API_KEY=secret\n");
        try (RunnerServer server = server()) {
            HttpResponse<String> models = get(server.port(), "/api/models", "tok");
            assertEquals(200, models.statusCode());
            assertTrue(models.body().contains("\"p\":{\"TARGET_MODEL\":\"m\",\"thinking\":\"high\",\"TARGET_THINKING\":\"high\"}"), models.body());
            assertFalse(models.body().contains("secret"), models.body());
        }
    }

    @Test
    void stateAndFiles() throws Exception {
        try (RunnerServer server = server()) {
            HttpResponse<String> state = get(server.port(), "/api/state", "tok");
            assertEquals(200, state.statusCode());
            assertTrue(state.body().contains("\"swe-bench\""));
            assertTrue(state.body().contains("\"eval/README.md\""));
            assertEquals(200, get(server.port(), "/api/files?path=eval%2FREADME.md", "tok").statusCode());
            assertEquals(400, get(server.port(), "/api/files?path=eval%2F..%2Fsettings.json", "tok").statusCode());
        }
    }

    @Test
    void otherHostNamesAreRefused() throws IOException {
        try (RunnerServer server = server();
             Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            OutputStream out = socket.getOutputStream();
            out.write(("GET /api/health HTTP/1.1\r\nHost: evil.example:" + server.port()
                    + "\r\nX-Runner-Token: tok\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            String answer = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(answer.startsWith("HTTP/1.1 403"), answer);
            assertFalse(answer.contains("ok"));
        }
    }
}
