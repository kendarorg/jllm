package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

class AgentTaskApprovalTest {
    @TempDir
    Path base;

    private RunExecutor model(Rig rig, AgentDefinition def) {
        return new RunExecutor(new AgentCatalog(List.of(def)), rig.sessions, () -> rig.loop.subAgents(), rig.model, null);
    }

    /** A flow task: attended (approvals are collected for the caller to ask about), in the chat of the flow. */
    private static RunRequest call(String agent, String user, Set<String> approved) {
        return new RunRequest("ann", agent, null, user, null, approved, RunRequest.Approvals.COLLECT, "flow: t 1", null,
                java.time.Duration.ofSeconds(30), null);
    }

    @Test
    void agentWithToolsRunsTheLoopOnceAndUsesItsTool() {
        Rig rig = new Rig(base);
        AtomicInteger calls = new AtomicInteger();
        rig.registered.add(tool("lookup", "T", ToolKind.READ_ONLY, (c, i) -> {
            calls.incrementAndGet();
            return "42";
        }));
        rig.model.enqueue(toolUse("t1", "lookup", "{}"), text("the answer is 42"));
        var def = new AgentDefinition("finder", "d", List.of("lookup"), "Find things.");
        RunResult r = model(rig, def).execute(call("finder", "what is it?", Set.of()));
        assertEquals(RunStatus.OK, r.status());
        assertEquals("the answer is 42", r.text());
        assertEquals(1, calls.get());
    }

    @Test
    void approvalNeededEndsTheTaskDeniedWithoutRunningTheTool() {
        Rig rig = new Rig(base);
        AtomicInteger calls = new AtomicInteger();
        rig.registered.add(tool("pay", "T", ToolKind.FILE_EDIT, (c, i) -> {
            calls.incrementAndGet();
            return "paid";
        }));
        rig.requiresApproval.put("pay", true);
        rig.model.enqueue(toolUse("t1", "pay", "{}"), text("done"));
        var def = new AgentDefinition("payer", "d", List.of("pay"), "Pay.");
        RunResult r = model(rig, def).execute(call("payer", "pay now", Set.of()));
        assertEquals(RunStatus.DENIED, r.status());
        assertEquals(List.of("pay"), r.approvalsNeeded());
        assertEquals(List.of(new RunResult.ToolCall("pay", RunResult.Outcome.APPROVAL_REQUIRED, false)), r.toolCalls());
        assertEquals(0, calls.get(), "an unapproved tool never runs");
    }

    @Test
    void toolApprovedByTheCallerRunsAndTheTaskChatBelongsToTheUser() {
        Rig rig = new Rig(base);
        AtomicInteger calls = new AtomicInteger();
        rig.registered.add(tool("pay", "T", ToolKind.FILE_EDIT, (c, i) -> {
            calls.incrementAndGet();
            return "paid";
        }));
        rig.requiresApproval.put("pay", true);
        rig.model.enqueue(toolUse("t1", "pay", "{}"), text("done"));
        var def = new AgentDefinition("payer", "d", List.of("pay"), "Pay.");
        RunResult r = model(rig, def).execute(call("payer", "pay now", Set.of("pay")));
        assertEquals(RunStatus.OK, r.status());
        assertEquals("done", r.text());
        assertEquals(List.of(), r.approvalsNeeded());
        assertEquals(1, calls.get());
        var mine = rig.sessions.list("ann");
        assertEquals(1, mine.size());
        assertEquals("flow: t 1", mine.get(0).title());
    }

    @Test
    void anUnattendedTaskIsDeniedTheCallAndGoesOn() {
        Rig rig = new Rig(base);
        AtomicInteger calls = new AtomicInteger();
        rig.registered.add(tool("pay", "T", ToolKind.FILE_EDIT, (c, i) -> {
            calls.incrementAndGet();
            return "paid";
        }));
        rig.registered.add(tool("ping", "T", ToolKind.READ_ONLY, (c, i) -> "pong"));
        rig.requiresApproval.put("pay", true);
        rig.model.enqueue(toolUse("t1", "pay", "{}"), toolUse("t2", "ping", "{}"), text("done without paying"));
        var def = new AgentDefinition("payer", "d", List.of("pay", "ping"), "Pay.");
        var req = new RunRequest("ann", "payer", null, "pay now", null, null, null, "flow: t 1", null,
                java.time.Duration.ofSeconds(30), null);
        RunResult r = model(rig, def).execute(req);
        assertEquals(RunStatus.OK, r.status());
        assertEquals(List.of(RunResult.Outcome.DENIED, RunResult.Outcome.OK),
                r.toolCalls().stream().map(RunResult.ToolCall::outcome).toList());
        assertEquals(0, calls.get());
    }
}
