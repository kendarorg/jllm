package org.kendar.llm.harness.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.llm.Usage;

/**
 * What a hook sees. Fields that do not apply to the event are null.
 *
 * @param text    USER_PROMPT: the message; STOP: the final answer; ROLE_CHANGED: a one-line summary
 * @param tool    PRE_TOOL, POST_TOOL: tool name
 * @param input   PRE_TOOL, POST_TOOL: tool input; ROLE_CHANGED: the change ({@code user}, {@code from}, {@code to},
 *                {@code group}, {@code reason})
 * @param output  POST_TOOL: tool output
 * @param isError POST_TOOL, POST_LLM, POST_AGENT: the tool, call or agent failed
 * @param agent   PRE_LLM, POST_LLM, PRE_AGENT, POST_AGENT: {@value #MAIN} or the sub-agent type name; STOP:
 *                {@value #MAIN} or the sub-agent label ({@code "<type> #<n>"})
 * @param durationMs POST_LLM, POST_TOOL: how long the call took; 0 when not measured (tracing adapters)
 * @param usage   POST_LLM: tokens of the call, or null
 * @param parent  PRE_TOOL, POST_TOOL: null for a call from the model; {@code run_js:<toolUseId>} for a call made by a
 *                script
 * @param attempt STOP: 1 for the first completion attempt, +1 after each {@link HookResult#continueWith} re-entry
 */
public record HookContext(HookEvent event, String chatId, String text, String tool, JsonNode input, String output,
                          boolean isError, String agent, long durationMs, Usage usage, String parent, int attempt) {

    public static final String MAIN = "main";

    /** PRE_LLM, PRE_AGENT: {@code text} is the prompt of the agent, or null. */
    public static HookContext before(HookEvent event, String chatId, String agent, String text) {
        return new HookContext(event, chatId, text, null, null, null, false, agent, 0L, null, null, 0);
    }

    /** POST_LLM: {@code text} is the model's text; POST_AGENT: the agent's answer or the failure message. */
    public static HookContext after(HookEvent event, String chatId, String agent, String text, boolean isError) {
        return new HookContext(event, chatId, text, null, null, null, isError, agent, 0L, null, null, 0);
    }

    /** POST_LLM with the duration and the token usage of the call (usage null when the call failed). */
    public static HookContext afterLlm(String chatId, String agent, String text, boolean isError, long durationMs,
                                       Usage usage) {
        return new HookContext(HookEvent.POST_LLM, chatId, text, null, null, null, isError, agent, durationMs, usage, null, 0);
    }

    public static HookContext prompt(String chatId, String text) {
        return new HookContext(HookEvent.USER_PROMPT, chatId, text, null, null, null, false, null, 0L, null, null, 0);
    }

    public static HookContext preTool(String chatId, String tool, JsonNode input) {
        return new HookContext(HookEvent.PRE_TOOL, chatId, null, tool, input, null, false, null, 0L, null, null, 0);
    }

    public static HookContext preTool(String chatId, String tool, JsonNode input, String parent) {
        return new HookContext(HookEvent.PRE_TOOL, chatId, null, tool, input, null, false, null, 0L, null, parent, 0);
    }

    public static HookContext postTool(String chatId, String tool, JsonNode input, String output, boolean isError,
                                       long durationMs, String parent) {
        return new HookContext(HookEvent.POST_TOOL, chatId, null, tool, input, output, isError, null, durationMs, null,
                parent, 0);
    }

    /** POST_TOOL with the duration of the call. */
    public static HookContext postTool(String chatId, String tool, JsonNode input, String output, boolean isError,
                                       long durationMs) {
        return new HookContext(HookEvent.POST_TOOL, chatId, null, tool, input, output, isError, null, durationMs, null, null, 0);
    }

    /**
     * STOP: the agent is about to finish.
     *
     * @param agent   {@value #MAIN} or the sub-agent label ({@code "<type> #<n>"})
     * @param text    the final answer
     * @param attempt 1 for the first attempt, +1 after each re-entry
     */
    public static HookContext stop(String chatId, String agent, String text, int attempt) {
        return new HookContext(HookEvent.STOP, chatId, text, null, null, null, false, agent, 0L, null, null, attempt);
    }

    /** AUDIT: no chat; {@code input} is the event ({@code action}, {@code actor}, {@code target}, {@code detail}). */
    public static HookContext audit(JsonNode event, String summary) {
        return new HookContext(HookEvent.AUDIT, null, summary, null, event, null, false, null, 0L, null, null, 0);
    }

    /** ROLE_CHANGED: no chat; {@code input} is the change, {@code text} a one-line summary. */
    public static HookContext roleChanged(JsonNode change, String summary) {
        return new HookContext(HookEvent.ROLE_CHANGED, null, summary, null, change, null, false, null, 0L, null, null, 0);
    }
}
