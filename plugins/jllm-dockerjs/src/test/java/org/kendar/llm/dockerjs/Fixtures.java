package org.kendar.llm.dockerjs;

import org.kendar.llm.harness.testsupport.HarnessTestSupport;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.js.CallAudit;
import org.kendar.llm.js.JsSettings;
import org.kendar.llm.js.ScriptPolicy;
import org.kendar.llm.js.ScriptRequest;
import org.kendar.llm.js.StandardScriptPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** Settings, clocks, tools and a policy for the engine tests. */
final class Fixtures {

    private Fixtures() {
    }

    static JsSettings settings(int maxWallSeconds, int maxCalls, int maxConcurrent) {
        JsSettings d = JsSettings.defaults();
        return new JsSettings(d.statementLimit(), d.maxTimeoutSeconds(), 1, d.fileJail(), maxWallSeconds, maxCalls,
                maxConcurrent, d.engine(), d.policy(), d.maxHeapMemory(), d.maxIsolateMemory(), d.maxStackFrames(),
                d.maxAstDepth(), d.maxRunAllocatedBytes(), d.heapKillRatio(), d.strategy(), d.roleStrategies(), true);
    }

    /** Short clocks: heartbeat 50 ms, silence 400 ms. */
    static Tuning fast() {
        return new Tuning(50, 400, 1_000, 200, 4 << 20, 50 * 1024, 1 << 20, 1 << 20, 256 * 1024, 1 << 20, 1_000, 5_000, 1_000);
    }

    static List<HarnessTool> tools(String... names) {
        List<HarnessTool> l = new ArrayList<>();
        for (String n : names) l.add(HarnessTestSupport.tool(n, "G", ToolKind.READ_ONLY, (c, i) -> ""));
        return l;
    }

    /** Policy, executed-call counter and audit trail of one run. */
    static final class Run {
        final AtomicInteger executed = new AtomicInteger();
        final List<CallAudit> audit = Collections.synchronizedList(new ArrayList<>());
        final ScriptPolicy policy;

        Run(Set<String> allowed, int maxCalls, StandardScriptPolicy.ToolInvoker invoker) {
            this.policy = new StandardScriptPolicy("t", allowed, maxCalls, (tool, args) -> {
                executed.incrementAndGet();
                return invoker.invoke(tool, args);
            }, audit::add);
        }

        ScriptRequest request(String code, int timeoutSeconds, List<HarnessTool> tools) {
            return new ScriptRequest("run", "chat-1", code, timeoutSeconds, tools, policy, null, null);
        }

        List<org.kendar.llm.js.CallDecision> decisions() {
            synchronized (audit) {
                return audit.stream().map(CallAudit::decision).toList();
            }
        }
    }
}
