package org.kendar.llm.js;

import org.kendar.llm.harness.tools.HarnessTool;

import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Everything an engine needs for one run.
 *
 * @param runId          names the run (the tool use id); unique per run
 * @param chatId         the chat the run belongs to; null outside a chat
 * @param code           the function body
 * @param timeoutSeconds script time, not counting time spent in tool calls
 * @param tools          the tools the script sees (names, descriptions, schemas); the same as the policy's allow list
 * @param policy         the enforcement path for every tool call; null when the script has no tools
 * @param cancelled      the user's stop flag (grace period applies); null for none
 * @param killNow        stop at once, without grace; null for none
 * @param limits         the settings as they are for this run: an engine takes the limits of a run (times, statements,
 *                       tool calls, call depth) from here, not from what it was opened with; null when they
 *                       are the same
 */
public record ScriptRequest(String runId, String chatId, String code, int timeoutSeconds,
                            Collection<HarnessTool> tools, ScriptPolicy policy, BooleanSupplier cancelled,
                            BooleanSupplier killNow, JsSettings limits) {

    public ScriptRequest {
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    /** A script without tools. */
    public static ScriptRequest of(String code, int timeoutSeconds) {
        return new ScriptRequest("run", null, code, timeoutSeconds, null, null, null, null, null);
    }

    /** {@link #limits()}, or the settings the engine was opened with when the request has none. */
    public JsSettings limitsOr(JsSettings opened) {
        return limits == null ? opened : limits;
    }

    public ScriptRequest withLimits(JsSettings limits) {
        return new ScriptRequest(runId, chatId, code, timeoutSeconds, tools, policy, cancelled, killNow, limits);
    }

    public ScriptRequest withTools(Collection<HarnessTool> tools, ScriptPolicy policy) {
        return new ScriptRequest(runId, chatId, code, timeoutSeconds, tools, policy, cancelled, killNow, limits);
    }

    public ScriptRequest withCancel(BooleanSupplier cancelled, BooleanSupplier killNow) {
        return new ScriptRequest(runId, chatId, code, timeoutSeconds, tools, policy, cancelled, killNow, limits);
    }
}
