package org.kendar.llm.harness.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.auth.AuthProvider;
import org.kendar.llm.harness.settings.McpServerSettings;

import java.net.http.HttpClient;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/** Transport of the servers started as a local process. */
public final class StdioMcpTransport implements McpTransport {

    @Override
    public boolean supports(McpServerSettings server) {
        return server.isStdio();
    }

    @Override
    public McpClient connect(McpServerSettings server, HttpClient http, ObjectMapper mapper,
                             List<String> inheritedEnv, Function<McpServerSettings, AuthProvider> oauth,
                             Consumer<String> onUnavailable) {
        return new McpStdioClient(mapper, server.name(), server.command(), server.args(), server.env(), inheritedEnv)
                .onUnavailable(onUnavailable);
    }
}
