package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.tools.ToolContext;

/**
 * The settings of one plugin as they are now. The most specific value wins: the user's, their role's, the global one,
 * the default of the field. Ask at each call: a change applies from the next one, on every node. A field that
 * {@linkplain SettingField#restart() needs a restart} keeps the value it had at the start.
 */
public interface PluginSettings {

    /** The values for the user of the chat the tool runs in. */
    JsonNode effective(ToolContext ctx);

    /** The values for the user of a chat (commands and hooks); null or unknown chat: the global values. */
    JsonNode effective(String chatId);

    /** The values for the user who sent the request. */
    JsonNode effective(WebRequest request);
}
