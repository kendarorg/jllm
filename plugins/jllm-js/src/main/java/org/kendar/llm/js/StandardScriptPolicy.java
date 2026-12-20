package org.kendar.llm.js;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The policy of {@code run_js}. Enforces, in this order: sequence and idempotency by call number, allow list, call
 * budget; then runs the call through the {@link ToolInvoker} (in the server, the tool catalog's invoke path, which
 * applies permission rules, hooks, approvals and taint) and audits every decision. Calls are strictly sequential.
 */
public final class StandardScriptPolicy implements ScriptPolicy {

    /** Logger of the audit trail; refusals that are {@link CallDecision#alertable} log at WARN. */
    public static final Logger AUDIT = LoggerFactory.getLogger("org.kendar.llm.js.audit");

    /** Executes one allowed call through the gated pipeline; throws with the tool's message on refusal or failure. */
    @FunctionalInterface
    public interface ToolInvoker {
        /** @throws RuntimeException with the message the script will see */
        String invoke(String tool, String argsJson);
    }

    private final String runId;
    private final Set<String> allowed;
    private final int maxCalls;
    private final ToolInvoker invoker;
    private final Consumer<CallAudit> audit;

    private int lastNumber;
    private String lastTool;
    private String lastArgs;
    private String lastResult;
    private ScriptPolicyException lastFailure;

    /**
     * @param runId    names the run in the audit trail
     * @param allowed  the allow list
     * @param maxCalls calls the run may make; a replay does not count
     * @param audit    receives every decision besides the log line; null for none
     */
    public StandardScriptPolicy(String runId, Set<String> allowed, int maxCalls, ToolInvoker invoker,
                                Consumer<CallAudit> audit) {
        this.runId = Objects.requireNonNull(runId);
        this.allowed = Set.copyOf(allowed);
        this.maxCalls = maxCalls;
        this.invoker = Objects.requireNonNull(invoker);
        this.audit = audit;
    }

    @Override
    public Set<String> allowedTools() {
        return allowed;
    }

    @Override
    public synchronized String call(int callNumber, String tool, String argsJson) {
        if (callNumber == lastNumber && lastNumber > 0) return replay(callNumber, tool, argsJson);
        if (callNumber != lastNumber + 1) {
            throw refuse(callNumber, tool, CallDecision.FORGED, "Call " + callNumber + " is out of sequence");
        }
        // from here the number is consumed, whatever the outcome: a refused call is answered, and replays of it too
        lastNumber = callNumber;
        lastTool = tool;
        lastArgs = argsJson;
        lastResult = null;
        lastFailure = null;
        if (!allowed.contains(tool)) {
            lastFailure = refuse(callNumber, tool, CallDecision.NOT_ALLOWED,
                    "Tool '" + tool + "' is not available to scripts");
            throw lastFailure;
        }
        if (callNumber > maxCalls) {
            lastFailure = refuse(callNumber, tool, CallDecision.BUDGET, "Too many tool calls in one script (limit "
                    + maxCalls + "): return what you have");
            throw lastFailure;
        }
        try {
            lastResult = invoker.invoke(tool, argsJson);
            record(callNumber, tool, CallDecision.ALLOWED, null);
            return lastResult;
        } catch (ScriptPolicyException e) {
            lastFailure = e;
            throw e;
        } catch (RuntimeException e) { // boundary: a refused or failed tool is the error of the script
            String m = e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            boolean refused = e instanceof org.kendar.llm.harness.tools.ToolCatalog.ToolCallException;
            lastFailure = new ScriptPolicyException(refused ? CallDecision.REFUSED : CallDecision.FAILED, m);
            record(callNumber, tool, lastFailure.decision(), m);
            throw lastFailure;
        }
    }

    private String replay(int callNumber, String tool, String argsJson) {
        if (!Objects.equals(tool, lastTool) || !Objects.equals(argsJson, lastArgs)) {
            throw refuse(callNumber, tool, CallDecision.FORGED,
                    "Call " + callNumber + " was redelivered with different content");
        }
        record(callNumber, tool, CallDecision.REPLAYED, null);
        if (lastFailure != null) throw lastFailure;
        return lastResult;
    }

    private ScriptPolicyException refuse(int callNumber, String tool, CallDecision decision, String message) {
        record(callNumber, tool, decision, message);
        return new ScriptPolicyException(decision, message);
    }

    private void record(int callNumber, String tool, CallDecision decision, String detail) {
        CallAudit a = new CallAudit(runId, callNumber, tool, decision, detail);
        if (decision.alertable()) {
            AUDIT.warn("ALERT run_js call refused run={} n={} tool={} decision={} detail={}", runId, callNumber, tool,
                    decision, detail);
        } else {
            AUDIT.info("run_js call run={} n={} tool={} decision={}", runId, callNumber, tool, decision);
        }
        if (audit != null) audit.accept(a);
    }
}
