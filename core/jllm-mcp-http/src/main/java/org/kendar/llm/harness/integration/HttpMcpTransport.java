package org.kendar.llm.harness.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.auth.AuthProvider;
import org.kendar.llm.harness.settings.McpServerSettings;

import java.net.http.HttpClient;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/** Transport of the servers reached over HTTP; adds the OAuth provider of a server with {@code oauth: true}. */
public final class HttpMcpTransport implements McpTransport {

    @Override
    public boolean supports(McpServerSettings server) {
        return !server.isStdio();
    }

    @Override
    public McpClient connect(McpServerSettings server, HttpClient http, ObjectMapper mapper,
                             List<String> inheritedEnv, Function<McpServerSettings, AuthProvider> oauth,
                             Consumer<String> onUnavailable) {
        McpHttpClient client = new McpHttpClient(http, mapper, server.url(), server.headers())
                .onUnavailable(onUnavailable);
        if (!Boolean.TRUE.equals(server.oauth())) return client;
        AuthProvider provider = oauth.apply(server);
        if (provider == null) {
            throw new IllegalStateException("MCP server '" + server.name() + "' needs OAuth, which is not configured");
        }
        return client.authProvider(provider);
    }
}
