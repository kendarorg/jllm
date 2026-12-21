package org.kendar.llm.js;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.tools.ToolCatalog;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class StandardScriptPolicyTest {

    private final List<CallAudit> audit = new ArrayList<>();
    private final AtomicInteger executed = new AtomicInteger();

    private StandardScriptPolicy policy(int max, StandardScriptPolicy.ToolInvoker invoker) {
        return new StandardScriptPolicy("r1", Set.of("write", "read"), max, invoker, audit::add);
    }

    private StandardScriptPolicy counting(int max) {
        return policy(max, (t, a) -> "out" + executed.incrementAndGet());
    }

    @Test
    void anAllowedCallRunsAndIsAudited() {
        assertEquals("out1", counting(5).call(1, "write", "{}"));

        assertEquals(List.of(CallDecision.ALLOWED), audit.stream().map(CallAudit::decision).toList());
        assertEquals("write", audit.get(0).tool());
    }

    @Test
    void aToolOutsideTheAllowListIsRefusedWithoutRunning() {
        ScriptPolicyException e = assertThrows(ScriptPolicyException.class, () -> counting(5).call(1, "bash", "{}"));

        assertEquals(CallDecision.NOT_ALLOWED, e.decision());
        assertEquals(0, executed.get());
        assertTrue(e.decision().alertable());
    }

    @Test
    void redeliveryOfTheLastNumberReturnsTheCachedResultAndDoesNotRunTheToolAgain() {
        StandardScriptPolicy p = counting(5);

        String first = p.call(1, "write", "{\"a\":1}");
        String again = p.call(1, "write", "{\"a\":1}");

        assertEquals(first, again);
        assertEquals(1, executed.get(), "no double write");
        assertEquals(CallDecision.REPLAYED, audit.get(1).decision());
    }

    @Test
    void aReplayDoesNotUseUpTheBudget() {
        StandardScriptPolicy p = counting(1);

        p.call(1, "read", "{}");
        p.call(1, "read", "{}");
        p.call(1, "read", "{}");

        assertEquals(1, executed.get());
        assertEquals(CallDecision.BUDGET, assertThrows(ScriptPolicyException.class, () -> p.call(2, "read", "{}")).decision());
    }

    @Test
    void aRedeliveryWithDifferentContentIsForgedAndDoesNotExecute() {
        StandardScriptPolicy p = counting(5);
        p.call(1, "write", "{\"a\":1}");

        assertEquals(CallDecision.FORGED, assertThrows(ScriptPolicyException.class,
                () -> p.call(1, "write", "{\"a\":2}")).decision());
        assertEquals(CallDecision.FORGED, assertThrows(ScriptPolicyException.class,
                () -> p.call(1, "read", "{\"a\":1}")).decision());
        assertEquals(1, executed.get());
    }

    @Test
    void aGapOrAnOldNumberIsForged() {
        StandardScriptPolicy p = counting(5);
        p.call(1, "read", "{}");
        p.call(2, "read", "{}");

        assertEquals(CallDecision.FORGED, assertThrows(ScriptPolicyException.class, () -> p.call(4, "read", "{}")).decision());
        assertEquals(CallDecision.FORGED, assertThrows(ScriptPolicyException.class, () -> p.call(1, "read", "{}")).decision());
        assertEquals(CallDecision.FORGED, assertThrows(ScriptPolicyException.class, () -> p.call(0, "read", "{}")).decision());
        assertEquals(2, executed.get());
    }

    @Test
    void theFirstCallMustBeNumberOne() {
        assertEquals(CallDecision.FORGED, assertThrows(ScriptPolicyException.class,
                () -> counting(5).call(2, "read", "{}")).decision());
    }

    @Test
    void aFailedCallIsReplayedAsTheSameFailureWithoutRerunning() {
        StandardScriptPolicy p = policy(5, (t, a) -> {
            executed.incrementAndGet();
            throw new IllegalStateException("disk full");
        });

        ScriptPolicyException first = assertThrows(ScriptPolicyException.class, () -> p.call(1, "write", "{}"));
        ScriptPolicyException again = assertThrows(ScriptPolicyException.class, () -> p.call(1, "write", "{}"));

        assertEquals("disk full", first.getMessage());
        assertEquals("disk full", again.getMessage());
        assertEquals(CallDecision.FAILED, first.decision());
        assertEquals(1, executed.get());
    }

    @Test
    void aRefusalByTheGateIsDistinctFromAFailure() {
        StandardScriptPolicy p = policy(5, (t, a) -> {
            throw new ToolCatalog.ToolCallException("denied by rule");
        });

        ScriptPolicyException e = assertThrows(ScriptPolicyException.class, () -> p.call(1, "write", "{}"));

        assertEquals(CallDecision.REFUSED, e.decision());
        assertEquals("denied by rule", e.getMessage());
    }

    @Test
    void theBudgetStopsTheCallsAfterTheLimit() {
        StandardScriptPolicy p = counting(2);
        p.call(1, "read", "{}");
        p.call(2, "read", "{}");

        ScriptPolicyException e = assertThrows(ScriptPolicyException.class, () -> p.call(3, "read", "{}"));

        assertEquals(CallDecision.BUDGET, e.decision());
        assertTrue(e.getMessage().contains("Too many tool calls") && e.getMessage().contains("limit 2"));
        assertEquals(2, executed.get());
    }
}
