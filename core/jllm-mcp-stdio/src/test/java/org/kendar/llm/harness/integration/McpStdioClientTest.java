package org.kendar.llm.harness.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.kendar.llm.harness.integration.testing.StdioFakeMcpServer;
import org.kendar.llm.harness.settings.McpServerSettings;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class McpStdioClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String JAVA = StdioFakeMcpServer.java();
    private static final List<String> FAKE_ARGS = StdioFakeMcpServer.args();
    private static final List<String> EXIT_ARGS = StdioFakeMcpServer.args("exit");

    private static List<String> loop(String... args) {
        return StdioFakeMcpServer.args(args);
    }

    @Test
    void crashedServerIsRestartedOnTheNextCall() throws Exception {
        try (McpStdioClient client = new McpStdioClient(MAPPER, "crash", JAVA, loop("crash"), Map.of(), null)) {
            assertEquals(1, client.listTools().size());
            IOException crash = assertThrows(IOException.class, () -> client.callTool("echo", null));
            assertFalse(crash instanceof McpUnavailableException);
            assertEquals(1, client.listTools().size());
            assertNull(client.unavailableReason());
        }
    }

    @Test
    void serverThatCannotBeRestartedBecomesUnavailable(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        List<String> reasons = new java.util.concurrent.CopyOnWriteArrayList<>();
        String marker = tmp.resolve("started").toString();
        try (McpStdioClient client = new McpStdioClient(MAPPER, "once", JAVA, loop("once", marker), Map.of(), null)
                .onUnavailable(reasons::add)) {
            assertEquals(1, client.listTools().size());
            assertThrows(IOException.class, () -> client.callTool("echo", null));

            McpUnavailableException e = assertThrows(McpUnavailableException.class, client::listTools);
            assertTrue(e.getMessage().contains(McpStdioClient.MAX_RESTART_TRIES + " tries"), e.getMessage());
            assertThrows(McpUnavailableException.class, client::listTools);
            assertEquals(1, reasons.size());
        }
    }

    @Test
    void closeDoesNotWaitForAPendingInitialize() throws Exception {
        McpStdioClient client = new McpStdioClient(MAPPER, "hang", JAVA, loop("hang"), Map.of(), null);
        java.util.concurrent.CompletableFuture<Throwable> init = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                client.initialize();
                return null;
            } catch (Exception e) {
                return e;
            }
        });
        Thread.sleep(1500); // the process is started and the handshake is waiting
        long start = System.nanoTime();
        client.close();
        assertTrue(System.nanoTime() - start < 5_000_000_000L, "close() waited for initialize");
        Throwable failure = init.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(failure instanceof IOException, String.valueOf(failure));
    }

    @Test
    void listsToolsAndCallsThemOverStdin() throws Exception {
        try (McpStdioClient client = new McpStdioClient(MAPPER, "fake", JAVA, FAKE_ARGS, Map.of(), null)) {
            List<JsonNode> tools = client.listTools();
            assertEquals(1, tools.size());
            assertEquals("echo", tools.get(0).path("name").asText());

            JsonNode result = client.callTool("echo", MAPPER.createObjectNode());
            assertEquals("hi", result.path("content").get(0).path("text").asText());
        }
    }

    @Test
    void failsWhenTheServerExitsBeforeAnswering() {
        try (McpStdioClient client = new McpStdioClient(MAPPER, "gone", JAVA, EXIT_ARGS, Map.of(), null)) {
            assertThrows(IOException.class, client::listTools);
        }
    }

    @ParameterizedTest
    @MethodSource("invalidServers")
    void serverNeedsExactlyOneTransport(String url, String command) {
        assertThrows(IllegalArgumentException.class,
                () -> new McpServerSettings("srv", url, null, null, null, null, command, null, null, null, null, null, null));
    }

    static Stream<Arguments> invalidServers() {
        return Stream.of(
                Arguments.of("http://localhost/mcp", "adexpert-python"),
                Arguments.of(null, null),
                Arguments.of("", " "));
    }
}
