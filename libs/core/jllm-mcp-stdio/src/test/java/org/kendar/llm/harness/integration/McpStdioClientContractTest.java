package org.kendar.llm.harness.integration;

import org.kendar.llm.harness.integration.testing.McpClientContract;
import org.kendar.llm.harness.integration.testing.StdioFakeMcpServer;

import java.util.Map;

/** The shared MCP client contract, for the stdio transport. */
class McpStdioClientContractTest extends McpClientContract {

    @Override
    protected McpClient newClient() {
        return new McpStdioClient(MAPPER, "fake", StdioFakeMcpServer.java(), StdioFakeMcpServer.args(), Map.of(),
                null);
    }
}
