package org.kendar.llm.js;

import java.util.Set;

/**
 * The one enforcement path of {@code run_js}, called by every {@link ScriptEngine} for each tool call a script makes:
 * allow list, call budget, sequencing and idempotency, gating, taint and audit. An engine only carries calls to it and
 * its answers back; it must not decide any of this itself. One instance serves one run.
 */
public interface ScriptPolicy {

    /** The tool names the script may call (the allow list); engines expose exactly these. */
    Set<String> allowedTools();

    /**
     * Decides and, when allowed, executes call number {@code callNumber} of this run. Numbers start at 1 and are
     * sequential. A repeat of the last number returns the earlier outcome without executing the tool again.
     *
     * @return the tool's raw output
     * @throws ScriptPolicyException when the call is refused or the tool fails; the message reaches the script as an
     *                               {@code Error}
     */
    String call(int callNumber, String tool, String argsJson);
}
