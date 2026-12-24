package org.kendar.llm.harness.integration.testing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.integration.McpClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What every {@link McpClient} does the same way: list the tools of a server and call one. A transport's test extends
 * it and gives a client connected to a server that offers one tool, {@code echo}, answering {@code hi}
 * ({@link StdioFakeMcpServer}, {@link HttpFakeMcpServer}).
 */
public abstract class McpClientContract {

    protected static final ObjectMapper MAPPER = new ObjectMapper();

    /** A new client of a healthy fake server; the contract closes it. */
    protected abstract McpClient newClient() throws Exception;

    @Test
    void listsTheTools() throws Exception {
        try (McpClient client = newClient()) {
            client.initialize();
            List<JsonNode> tools = client.listTools();
            assertEquals(1, tools.size());
            assertEquals("echo", tools.get(0).path("name").asText());
        }
    }

    @Test
    void callsATool() throws Exception {
        try (McpClient client = newClient()) {
            client.initialize();
            client.listTools();
            JsonNode result = client.callTool("echo", MAPPER.createObjectNode());
            assertEquals("hi", result.path("content").get(0).path("text").asText());
        }
    }

    @Test
    void closingTwiceAndEndingASessionAreHarmless() throws Exception {
        McpClient client = newClient();
        client.initialize();
        assertDoesNotThrow(() -> client.closeSession("nobody"));
        assertDoesNotThrow(client::close);
        assertDoesNotThrow(client::close);
    }
}
