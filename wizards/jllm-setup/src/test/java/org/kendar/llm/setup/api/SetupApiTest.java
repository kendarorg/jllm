package org.kendar.llm.setup.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.SetupServer;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SetupApiTest {

    private static final String TOKEN = "api-token";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    private final HttpClient client = HttpClient.newHttpClient();
    private SetupServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void draftSurvivesARestartOfTheServer() throws Exception {
        start();
        send("POST", "/api/start", "{\"source\":\"empty\"}");
        send("PUT", "/api/draft", "{\"providers\":[{\"name\":\"openai\"}]}");
        server.close();

        start();
        JsonNode draft = MAPPER.readTree(send("GET", "/api/draft", null).body());

        assertTrue(draft.get("exists").asBoolean());
        assertEquals("empty", draft.get("source").asText());
        assertEquals("providers", draft.get("sections").get(0).asText());
    }

    @Test
    void folderListingShowsFoldersAndOnlyTheAskedFiles() throws Exception {
        Path base = Files.createDirectories(dir.resolve("browse"));
        Files.createDirectories(base.resolve(".jllm"));
        Files.writeString(base.resolve("jllm-web.jar"), "");
        Files.writeString(base.resolve("notes.txt"), "");
        start();
        String folder = base.toString().replace("\\", "\\\\");

        JsonNode dirs = MAPPER.readTree(send("POST", "/api/fs/list", "{\"path\":\"" + folder + "\"}").body());
        JsonNode jars = MAPPER.readTree(send("POST", "/api/fs/list",
                "{\"path\":\"" + folder + "\",\"files\":true,\"suffix\":\".jar\"}").body());
        JsonNode missing = MAPPER.readTree(send("POST", "/api/fs/list",
                "{\"path\":\"" + base.resolve("nope").resolve("deeper").toString().replace("\\", "\\\\") + "\"}").body());

        assertEquals(1, dirs.get("entries").size());
        assertEquals(".jllm", dirs.at("/entries/0/name").asText());
        assertEquals(2, jars.get("entries").size());
        assertEquals("jllm-web.jar", jars.at("/entries/1/name").asText());
        assertEquals(base.toAbsolutePath().normalize().toString(), missing.get("path").asText());
    }

    @Test
    void startFromAnotherSourceReturnsConflictUntilConfirmed() throws Exception {
        start();
        send("POST", "/api/start", "{\"source\":\"empty\"}");
        Files.createDirectories(dir.resolve("project").resolve(".jllm"));
        Files.writeString(dir.resolve("project").resolve(".jllm").resolve("settings.json"), "{\"defaultProvider\":\"openai\"}");

        HttpResponse<String> warning = send("POST", "/api/start", "{\"source\":\"directory\"}");
        HttpResponse<String> confirmed = send("POST", "/api/start", "{\"source\":\"directory\",\"confirmOverwrite\":true}");

        assertEquals(409, warning.statusCode());
        assertEquals("overwrite_confirmation_required", MAPPER.readTree(warning.body()).get("error").asText());
        assertEquals(200, confirmed.statusCode());
        assertEquals("defaultProvider", MAPPER.readTree(send("GET", "/api/draft", null).body()).get("sections").get(0).asText());
    }

    @Test
    void startOptionsListTheJllmDirectories() throws Exception {
        start();

        JsonNode options = MAPPER.readTree(send("GET", "/api/start", null).body());

        assertFalse(options.get("draft").get("exists").asBoolean());
        assertEquals(2, options.get("directories").size());
        assertFalse(options.get("directories").get(0).get("hasSettings").asBoolean());
    }

    @Test
    void invalidStartBodyIsBadRequest() throws Exception {
        start();

        HttpResponse<String> response = send("POST", "/api/start", "{not json");

        assertEquals(400, response.statusCode());
    }

    @Test
    void draftEndpointsRequireTheToken() throws Exception {
        start();
        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(uri("/api/draft")).build(), HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
    }

    @Test
    void providersSavedThroughTheApiAreShownPrefilledAfterARestart() throws Exception {
        start();
        send("POST", "/api/start", "{\"source\":\"empty\"}");
        HttpResponse<String> saved = send("PUT", "/api/groups/providers",
                "{\"providers\":[{\"name\":\"claude\",\"type\":\"anthropic\",\"apiKey\":\"${ANTHROPIC_API_KEY}\"}],"
                        + "\"defaultProvider\":\"claude\"}");
        server.close();

        start();
        JsonNode reopened = MAPPER.readTree(send("GET", "/api/groups/providers", null).body());

        assertEquals(200, saved.statusCode());
        assertEquals("claude", reopened.get("providers").get(0).get("name").asText());
        assertEquals("${ANTHROPIC_API_KEY}", reopened.get("providers").get(0).get("apiKey").asText());
        assertEquals("claude", reopened.get("defaultProvider").asText());
    }

    @Test
    void literalSecretIsRefusedWithBadRequest() throws Exception {
        start();
        send("POST", "/api/start", "{\"source\":\"empty\"}");

        HttpResponse<String> response = send("PUT", "/api/groups/providers",
                "{\"providers\":[{\"name\":\"claude\",\"type\":\"anthropic\",\"apiKey\":\"sk-ant-live\"}]}");

        assertEquals(400, response.statusCode());
        assertEquals("bad_request", MAPPER.readTree(response.body()).get("error").asText());
    }

    @Test
    void groupEndpointsNeedADraftFirst() throws Exception {
        start();

        HttpResponse<String> response = send("PUT", "/api/groups/integrations", "{}");

        assertEquals(409, response.statusCode());
    }

    @Test
    void anInvalidPathIsAnsweredAsABadRequest() throws Exception {
        start();
        send("POST", "/api/start", "{\"source\":\"empty\"}");

        HttpResponse<String> response = send("PUT", "/api/groups/start",
                "{\"ui\":\"cli\",\"store\":{\"kind\":\"directory\",\"directory\":\"a\\u0000b\"},\"level\":\"quick\"}");

        assertEquals(400, response.statusCode());
        assertEquals("bad_request", MAPPER.readTree(response.body()).get("error").asText());
    }

    private void start() throws IOException {
        DraftService drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        server = new SetupServer(TOKEN, 0, new SetupApi(drafts));
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header(SetupServer.TOKEN_HEADER, TOKEN)
                .header("Content-Type", "application/json")
                .method(method, publisher)
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }
}
