package org.kendar.llm.harness.integration;

import org.junit.jupiter.api.AfterEach;
import org.kendar.llm.harness.integration.testing.HttpFakeMcpServer;
import org.kendar.llm.harness.integration.testing.McpClientContract;

import java.net.http.HttpClient;
import java.util.Map;

/** The shared MCP client contract, for the streamable-HTTP transport. */
class McpHttpClientContractTest extends McpClientContract {

    private HttpFakeMcpServer server;

    @Override
    protected McpClient newClient() {
        server = new HttpFakeMcpServer();
        return new McpHttpClient(HttpClient.newHttpClient(), MAPPER, server.url(), Map.of());
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.close();
    }
}
