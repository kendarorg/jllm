package org.kendar.llm.setup.probe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProbesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KEY = "secret-key";
    private static final String OPENAPI = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"Orders\",\"version\":\"1\"},"
            + "\"paths\":{\"/orders\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";

    @TempDir
    Path dir;

    private HttpServer server;
    private String base;
    private Probes probes;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/v1/models", exchange -> {
            boolean authorized = KEY.equals(exchange.getRequestHeaders().getFirst("x-api-key"))
                    && exchange.getRequestHeaders().getFirst("anthropic-version") != null;
            reply(exchange, authorized ? 200 : 401, "{\"data\":[]}");
        });
        server.createContext("/mcp", exchange -> {
            if (!("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                reply(exchange, 401, "denied");
                return;
            }
            JsonNode request = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            if (!request.has("id")) {
                reply(exchange, 202, "");
                return;
            }
            String result = "tools/list".equals(request.path("method").asText())
                    ? "{\"tools\":[{\"name\":\"search\",\"description\":\"Find pages\\nmore\"},{\"name\":\"drop.all\"}]}"
                    : "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},"
                    + "\"serverInfo\":{\"name\":\"docs\",\"version\":\"1\"}}";
            String body = "{\"jsonrpc\":\"2.0\",\"id\":" + request.get("id").asLong() + ",\"result\":" + result + "}";
            reply(exchange, 200, body);
        });
        server.createContext("/openapi.json", exchange -> reply(exchange, 200, OPENAPI));
        server.createContext("/not-openapi", exchange -> reply(exchange, 200, "{\"hello\":true}"));
        server.start();
        probes = new Probes(HttpClient.newHttpClient(), Map.of("PROBE_KEY", KEY, "WRONG_KEY", "nope")::get);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** A path as a JSON string value: backslashes of Windows paths escaped. */
    private static String esc(Path path) {
        return path.toString().replace("\\", "\\\\");
    }

    @Test
    void providerAnswersItsModelListWithTheKeyFromTheEnvironment() throws Exception {
        Probes.Probe result = probes.provider(provider("{\"name\":\"claude\",\"type\":\"anthropic\","
                + "\"baseUrl\":\"" + base + "\",\"apiKey\":\"${PROBE_KEY}\"}"), null);

        assertTrue(result.ok(), result.message());
    }

    @Test
    void providerRefusedWhenTheKeyIsWrong() throws Exception {
        Probes.Probe result = probes.provider(provider("{\"name\":\"claude\",\"type\":\"anthropic\","
                + "\"baseUrl\":\"" + base + "\",\"apiKey\":\"${WRONG_KEY}\"}"), null);

        assertFalse(result.ok());
        assertEquals(401, result.status());
        assertTrue(result.message().contains("refused the key"), result.message());
    }

    @Test
    void providerNamesTheMissingVariableWithoutTouchingTheKey() throws Exception {
        Probes.Probe result = probes.provider(provider("{\"name\":\"claude\",\"type\":\"anthropic\","
                + "\"baseUrl\":\"" + base + "\",\"apiKey\":\"${ABSENT_KEY}\"}"), null);

        assertFalse(result.ok());
        assertTrue(result.message().contains("export ABSENT_KEY=<value>"), result.message());
    }

    @Test
    void providerUsesTheTypedKeyWhenTheVariableIsNotSet() throws Exception {
        Probes.Probe result = probes.provider(provider("{\"name\":\"claude\",\"type\":\"anthropic\","
                + "\"baseUrl\":\"" + base + "\",\"apiKey\":\"${ABSENT_KEY}\"}"), KEY);

        assertTrue(result.ok(), result.message());
    }

    @Test
    void providerUnreachableWhenNothingListens() throws Exception {
        int closed = freePort();
        Probes.Probe result = probes.provider(provider("{\"name\":\"local\",\"type\":\"ollama\","
                + "\"baseUrl\":\"http://127.0.0.1:" + closed + "\"}"), null);

        assertFalse(result.ok());
        assertTrue(result.message().startsWith("Cannot reach"), result.message());
    }

    @Test
    void fakeProviderPassesWithoutKeyOrNetwork() throws Exception {
        Probes.Probe result = probes.provider(provider("{\"name\":\"fake\",\"type\":\"fake\"}"), null);

        assertTrue(result.ok(), result.message());
    }

    @Test
    void mcpServerCompletesInitializeWithTheReferencedHeader() throws Exception {
        Probes.Probe result = probes.mcp(MAPPER.readTree("{\"name\":\"docs\",\"url\":\"" + base + "/mcp\","
                + "\"headers\":{\"Authorization\":\"Bearer ${PROBE_KEY}\"}}"));

        assertTrue(result.ok(), result.message());
    }

    @Test
    void mcpServerWithOAuthAnswering401IsAcceptedForSignInAtFirstRun() throws Exception {
        Probes.Probe result = probes.mcp(MAPPER.readTree("{\"name\":\"docs\",\"url\":\"" + base + "/mcp\",\"oauth\":true}"));

        assertTrue(result.ok(), result.message());
        assertTrue(result.message().contains("sign in"), result.message());
    }

    @Test
    void mcpServerWithoutOAuthAnswering401Fails() throws Exception {
        Probes.Probe result = probes.mcp(MAPPER.readTree("{\"name\":\"docs\",\"url\":\"" + base + "/mcp\"}"));

        assertFalse(result.ok());
    }

    @Test
    void stdioServerThatDoesNotExistFailsWithoutHanging() throws Exception {
        Probes.Probe result = probes.mcp(MAPPER.readTree("{\"name\":\"local\",\"command\":\""
                + esc(dir.resolve("no-such-mcp-binary")) + "\"}"));

        assertFalse(result.ok());
        assertTrue(result.message().startsWith("The MCP server did not answer initialize"), result.message());
    }

    @Test
    void openApiUrlThatParsesIsOk() throws Exception {
        Probes.Probe result = probes.openApi(MAPPER.readTree("{\"name\":\"orders\",\"openApiUrl\":\"" + base + "/openapi.json\"}"));

        assertTrue(result.ok(), result.message());
        assertTrue(result.message().contains("1 paths"), result.message());
    }

    @Test
    void openApiUrlThatIsNotOpenApiFails() throws Exception {
        Probes.Probe result = probes.openApi(MAPPER.readTree("{\"name\":\"orders\",\"openApiUrl\":\"" + base + "/not-openapi\"}"));

        assertFalse(result.ok());
        assertTrue(result.message().startsWith("Not a valid OpenAPI document"), result.message());
    }

    @Test
    void openApiUrlThatIsMissingFailsWithTheStatus() throws Exception {
        Probes.Probe result = probes.openApi(MAPPER.readTree("{\"name\":\"orders\",\"openApiUrl\":\"" + base + "/nothing\"}"));

        assertFalse(result.ok());
        assertTrue(result.message().contains("HTTP 404"), result.message());
    }

    @Test
    void openApiFileIsReadFromDisk() throws Exception {
        Path file = Files.writeString(dir.resolve("orders.json"), OPENAPI);

        Probes.Probe result = probes.openApi(MAPPER.readTree("{\"name\":\"orders\",\"openApiFile\":\"" + esc(file) + "\"}"));

        assertTrue(result.ok(), result.message());
    }

    @Test
    void mcpToolsAreListedWithTheirJllmNamesAndTheDenyListApplied() throws Exception {
        Probes.ToolListing listing = probes.mcpTools(MAPPER.readTree("{\"name\":\"docs\",\"url\":\"" + base + "/mcp\","
                + "\"headers\":{\"Authorization\":\"Bearer ${PROBE_KEY}\"},\"denyList\":[\"drop*\"]}"));

        assertTrue(listing.ok(), listing.message());
        assertEquals(List.of(new Probes.ToolEntry("search", "mcp__docs__search", "Find pages")), listing.tools());
    }

    @Test
    void mcpToolsOfAnOAuthServerAreKnownAfterTheSignIn() throws Exception {
        Probes.ToolListing listing = probes.mcpTools(MAPPER.readTree("{\"name\":\"docs\",\"url\":\"" + base
                + "/mcp\",\"oauth\":true}"));

        assertFalse(listing.ok());
        assertTrue(listing.message().contains("sign-in"), listing.message());
    }

    @Test
    void apiToolsArePlacedUnderTheirPathAndMethod() throws Exception {
        Path file = Files.writeString(dir.resolve("pets.json"), "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"P\","
                + "\"version\":\"1\"},\"paths\":{"
                + "\"/pets\":{\"get\":{\"operationId\":\"listPets\",\"summary\":\"All pets\","
                + "\"responses\":{\"200\":{\"description\":\"ok\"}}}},"
                + "\"/pets/{id}\":{\"delete\":{\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}");

        Probes.ToolListing listing = probes.apiTools(MAPPER.readTree("{\"name\":\"pets\",\"baseUrl\":\"http://x\","
                + "\"openApiFile\":\"" + esc(file) + "\"}"));

        assertTrue(listing.ok(), listing.message());
        assertEquals(List.of(new Probes.ToolEntry("pets/GET", "pets__listPets", "All pets"),
                new Probes.ToolEntry("pets/{id}/DELETE", "pets__DELETE__pets__id_", "")), listing.tools());
    }

    @Test
    void modelsUrlKeepsAnthropicVersionPrefixOnce() {
        assertEquals("https://api.anthropic.com/v1/models", Probes.modelsUrl("anthropic", "https://api.anthropic.com"));
        assertEquals("https://api.anthropic.com/v1/models", Probes.modelsUrl("anthropic", "https://api.anthropic.com/v1/"));
        assertEquals("http://localhost:4000/v1/models", Probes.modelsUrl("litellm", "http://localhost:4000/v1"));
    }

    private static JsonNode provider(String json) throws IOException {
        return MAPPER.readTree(json);
    }

    private static int freePort() throws IOException {
        try (var socket = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static void reply(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Test
    void openApiHeadersGoOnlyToTheHostOfTheDocument() throws Exception {
        HttpServer other = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        java.util.concurrent.atomic.AtomicReference<String> leaked = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> sent = new java.util.concurrent.atomic.AtomicReference<>();
        other.createContext("/schema.json", exchange -> {
            leaked.set(String.valueOf(exchange.getRequestHeaders().getFirst("X-Api-Key")));
            reply(exchange, 200, "{\"type\":\"object\",\"properties\":{\"id\":{\"type\":\"string\"}}}");
        });
        other.start();
        try {
            String spec = "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"Orders\",\"version\":\"1\"},\"paths\":{\"/orders\":"
                    + "{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":"
                    + "{\"schema\":{\"$ref\":\"http://127.0.0.1:" + other.getAddress().getPort() + "/schema.json\"}}}}}}}}}";
            server.createContext("/ref-openapi.json", exchange -> {
                sent.set(exchange.getRequestHeaders().getFirst("X-Api-Key"));
                reply(exchange, 200, spec);
            });
            Probes.Probe result = probes.openApi(MAPPER.readTree("{\"name\":\"orders\",\"openApiUrl\":\"" + base
                    + "/ref-openapi.json\",\"headers\":{\"X-Api-Key\":\"${PROBE_KEY}\"}}"));

            assertTrue(result.ok(), result.message());
            assertEquals(KEY, sent.get());
            assertEquals("null", leaked.get(), "the schema host is another origin: it must not get the key");
        } finally {
            other.stop(0);
        }
    }

    @Test
    void sameOriginComparesSchemeHostAndPort() throws Exception {
        var matcher = Probes.sameOrigin("https://api.example.com/openapi.json");
        assertTrue(matcher.test(java.net.URI.create("https://API.example.com:443/x").toURL()));
        assertFalse(matcher.test(java.net.URI.create("http://api.example.com/x").toURL()));
        assertFalse(matcher.test(java.net.URI.create("https://api.example.com:8443/x").toURL()));
        assertFalse(matcher.test(java.net.URI.create("https://evil.example.com/x").toURL()));
        assertFalse(Probes.sameOrigin(null).test(java.net.URI.create("https://api.example.com/x").toURL()));
    }
}
