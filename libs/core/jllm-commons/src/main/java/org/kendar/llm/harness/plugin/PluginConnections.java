package org.kendar.llm.harness.plugin;

import org.kendar.llm.harness.tools.ToolContext;

import java.util.Map;

/**
 * The credentials of the {@linkplain UserConnection connections} of one plugin. The user is the one of the chat or of
 * the request, never one named in the arguments of a tool: the model cannot choose whose account is used.
 * <p>
 * Every method throws {@link org.kendar.llm.harness.auth.LoginRequiredException} when that user is not connected (the
 * user is then asked to connect), {@link IllegalArgumentException} for a name the plugin did not declare and
 * {@link IllegalStateException} for a connection the administrator has not configured.
 */
public interface PluginConnections {

    /** The headers of a call made for the user of the chat the tool runs in. */
    Map<String, String> headers(ToolContext ctx, String connection);

    /** The headers of a call made for the user of a chat (commands and hooks). */
    Map<String, String> headers(String chatId, String connection);

    /** The headers of a call made for the user who sent the request. */
    Map<String, String> headers(WebRequest request, String connection);

    /** The other system answered 401: the next {@link #headers(ToolContext, String)} refreshes the token. */
    void unauthorized(ToolContext ctx, String connection);

    /** As {@link #unauthorized(ToolContext, String)}, for a call made for a request. */
    void unauthorized(WebRequest request, String connection);
}
