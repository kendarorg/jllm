package org.kendar.llm.js;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.testsupport.HarnessTestSupport;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolKind;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Policy parity: every {@link ScriptEngine} must carry the calls of a script to the {@link ScriptPolicy} and nothing
 * else, so the decisions are the same on every engine. Another module (jllm-dockerjs) extends this class in its own
 * tests, implementing {@link #engine()}; it is shipped in the {@code tests} classifier jar of jllm-js
 * ({@code org.kendar.llm:jllm-js:test-jar}).
 */
public abstract class ScriptEngineParityBase {

    /** The engine under test, opened once per call; closed by the base. */
    protected abstract ScriptEngine engine();

    /** The script: five calls, one of each outcome. Uses only {@code tools.a} and {@code tools.b}. */
    protected static final String SCRIPT = "const out = [];"
            + "const go = (t, a) => { try { out.push(String(tools[t](a))); } catch (e) { out.push('E:' + e.message); } };"
            + "go('a', {x: 1}); go('b', {}); go('a', {x: 9}); go('a', {x: 2}); go('a', {x: 3});"
            + "return out;";

    /** The decisions every engine must produce for {@link #SCRIPT}, in call order. */
    protected static final List<CallDecision> EXPECTED = List.of(CallDecision.ALLOWED, CallDecision.NOT_ALLOWED,
            CallDecision.FAILED, CallDecision.ALLOWED, CallDecision.BUDGET);

    @Test
    public void everyEngineGetsTheSameDecisionsAndTheToolRunsOnlyWhenAllowed() {
        List<CallAudit> audit = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger executed = new AtomicInteger();
        HarnessTool a = HarnessTestSupport.tool("a", "G", ToolKind.READ_ONLY, (c, i) -> "");
        HarnessTool b = HarnessTestSupport.tool("b", "G", ToolKind.READ_ONLY, (c, i) -> "");
        ScriptPolicy policy = new StandardScriptPolicy("parity", Set.of("a"), 4, (tool, args) -> {
            executed.incrementAndGet();
            if (args.contains("9")) throw new IllegalStateException("boom");
            return "ok:" + tool;
        }, audit::add);

        JsResult r;
        try (ScriptEngine e = engine()) {
            r = e.run(ScriptRequest.of(SCRIPT, 30).withTools(List.of(a, b), policy));
        }

        assertTrue(r.ok(), r.toString());
        assertEquals(EXPECTED, audit.stream().map(CallAudit::decision).toList(), audit.toString());
        assertEquals(List.of(1, 2, 3, 4, 5), audit.stream().map(CallAudit::callNumber).toList(),
                "calls are numbered 1.. in order");
        assertEquals(2 + 1, executed.get(), "only the allowed calls reached the invoker (a, a with x=9, a)");
        assertTrue(r.value().contains("ok:a") && r.value().contains("not available to scripts")
                && r.value().contains("boom") && r.value().contains("Too many tool calls"), r.value());
    }
}
