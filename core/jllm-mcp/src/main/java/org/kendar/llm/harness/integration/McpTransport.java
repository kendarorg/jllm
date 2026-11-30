package org.kendar.llm.harness.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.auth.AuthProvider;
import org.kendar.llm.harness.settings.McpServerSettings;

import java.net.http.HttpClient;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/** Builds the {@link McpClient} for one kind of MCP server; discovered with {@link java.util.ServiceLoader}. */
public interface McpTransport {

    /** True when this transport serves the server (stdio or http). */
    boolean supports(McpServerSettings server);

    /** A client for the server, not yet connected. See {@link McpToolProvider#connect}. */
    McpClient connect(McpServerSettings server, HttpClient http, ObjectMapper mapper, List<String> inheritedEnv,
                      Function<McpServerSettings, AuthProvider> oauth, Consumer<String> onUnavailable);
}
