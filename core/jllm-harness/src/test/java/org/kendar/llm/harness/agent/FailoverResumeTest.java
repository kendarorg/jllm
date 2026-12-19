package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessMetrics;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.hooks.Hooks;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.sandbox.DirLayout;
import org.kendar.llm.harness.sandbox.LocalSandboxExecutor;
import org.kendar.llm.harness.sandbox.SnapshotOutcome;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/**
 * A run taken over from a dead node ({@link AgentLoop#resume}): it goes on from the stored log, the calls the dead
 * node left without result are answered by kind, the workspace is put back only to a snapshot of the last boundary,
 * and the run is told, audited and counted.
 */
class FailoverResumeTest {

    @TempDir
    Path base;
    Rig rig;
    String chatId;
    final List<String> sandboxCalls = Collections.synchronizedList(new ArrayList<>());
    final List<String> failovers = Collections.synchronizedList(new ArrayList<>());
    final List<HookEvent> hooks = Collections.synchronizedList(new ArrayList<>());
    final List<String> told = Collections.synchronizedList(new ArrayList<>());
    final List<Boolean> changedAtStop = Collections.synchronizedList(new ArrayList<>());
    volatile boolean restores = true;

    @BeforeEach
    void setUp() {
        rig = new Rig(base, new HarnessMetrics() {
            @Override public void modelCall(String user, Duration d, String outcome) { }
            @Override public void tokens(String user, Usage u) { }
            @Override public void toolCall(String tool, String outcome, Duration d) { }
            @Override public void turn() { }
            @Override public void compaction(int tier) { }
            @Override public void approval(String kind, boolean approved) { }

            @Override
            public void failover(String outcome) {
                failovers.add(outcome);
            }
        }, new org.kendar.llm.harness.session.InMemoryChatSessionStore());
        rig.sandbox(new LocalSandboxExecutor(DirLayout.of(rig.config)) {
            @Override
            public boolean restoreSnapshot(String chat, long step) {
                sandboxCalls.add("restore@" + step);
                return restores;
            }

            @Override
            public SnapshotOutcome snapshot(String chat, long step, String reason) {
                sandboxCalls.add(reason + "@" + step);
                return SnapshotOutcome.TAKEN;
            }
        });
        rig.register(tool("look", "G", ToolKind.READ_ONLY, (c, in) -> "seen"));
        rig.register(tool("edit", "G", ToolKind.FILE_EDIT, (c, in) -> "edited"));
        rig.register(tool("run", "G", ToolKind.OTHER, (c, in) -> "ran"));
        rig.hooks = new Hooks();
        for (HookEvent e : List.of(HookEvent.AUDIT, HookEvent.PRE_AGENT, HookEvent.USER_PROMPT)) {
            rig.hooks.add(e, ctx -> {
                hooks.add(ctx.event());
                return HookResult.allow();
            });
        }
        rig.hooks.add(HookEvent.STOP, ctx -> {
            changedAtStop.add(rig.loop.guards().changedInRun(chatId, HookContext.MAIN));
            return HookResult.allow();
        });
        rig.loop = rig.loopWith(rig.model);
        rig.loop.guards().onWorkspace((chat, step) -> told.add(String.valueOf(step)));
        chatId = rig.newChat();
    }

    private ArrayNode log() {
        return rig.sessions.messages(rig.sessions.get(chatId));
    }

    /** The log the dead node left: the user message and an assistant message whose calls have no results. */
    private void leftByTheDeadNode(String... calls) {
        ArrayNode m = log();
        ObjectNode user = m.addObject().put("role", "user");
        user.putArray("content").addObject().put("type", "text").put("text", "go");
        ObjectNode assistant = m.addObject().put("role", "assistant");
        ArrayNode content = assistant.putArray("content");
        for (int i = 0; i < calls.length; i++) {
            ObjectNode use = content.addObject().put("type", "tool_use").put("id", "c" + i).put("name", calls[i]);
            use.putObject("input");
        }
        rig.sessions.saveMessages(chatId, m);
    }

    private String resultOf(String id) {
        for (JsonNode msg : log()) {
            for (JsonNode b : msg.path("content")) {
                if ("tool_result".equals(b.path("type").asText()) && id.equals(b.path("tool_use_id").asText())) {
                    JsonNode c = b.path("content");
                    return c.isTextual() ? c.asText() : c.toString();
                }
            }
        }
        return null;
    }

    @Test
    void interruptedCallsAreAnsweredByKindAndTheWorkspaceIsPutBackToTheLastBoundary() {
        leftByTheDeadNode("look", "edit", "run", "gone-tool");
        rig.model.enqueue(text("carried on"));
        Events events = new Events();

        AgentLoop.Outcome o = rig.loop.resume(chatId, "go", new AgentLoop.Failover("node-a", 0, 1L), events,
                () -> false, null);

        assertEquals(AgentLoop.Outcome.COMPLETED, o);
        assertEquals("restore@1", sandboxCalls.get(0));
        assertTrue(resultOf("c0").contains(AgentLoop.INTERRUPTED_READ), resultOf("c0"));
        assertTrue(resultOf("c1").contains(AgentLoop.INTERRUPTED_EDIT_RESTORED), resultOf("c1"));
        assertTrue(resultOf("c2").contains(AgentLoop.INTERRUPTED_OTHER), resultOf("c2"));
        assertTrue(resultOf("c3").contains(AgentLoop.INTERRUPTED_OTHER), "an unknown tool may have done anything");
        assertEquals(1, rig.model.requests.size(), "the model decides what to do with them");
        assertTrue(log().toString().contains("carried on"));
        assertEquals(List.of("resumed"), failovers);
        assertTrue(hooks.contains(HookEvent.AUDIT));
        assertTrue(hooks.contains(HookEvent.PRE_AGENT), "plugins that keep a run open start a new one");
        assertFalse(hooks.contains(HookEvent.USER_PROMPT), "the prompt was handled by the dead node");
        assertEquals(List.of(true), changedAtStop,
                "what the dead node ran is unknown: a STOP hook with onlyIfChanged still checks");
        assertTrue(events.types().contains("run_failover"));
        assertEquals(4, events.types().stream().filter("tool_result"::equals).count(), "the client sees them end");
        assertFalse(sandboxCalls.stream().anyMatch(c -> c.startsWith("run-end")), "nothing changed since the restore");
    }

    @Test
    void withoutASnapshotOfTheLastBoundaryTheWorkspaceIsLeftAndAnEditMayBeHalfDone() {
        leftByTheDeadNode("edit");
        rig.model.enqueue(text("checked"));

        rig.loop.resume(chatId, "go", new AgentLoop.Failover("node-a", 0, null), new Events(), () -> false, null);

        assertFalse(sandboxCalls.stream().anyMatch(c -> c.startsWith("restore")));
        assertTrue(resultOf("c0").contains(AgentLoop.INTERRUPTED_EDIT), resultOf("c0"));
        assertEquals("null", told.get(0), "the workspace matches no snapshot");
        assertTrue(sandboxCalls.contains("run-end@" + log().size()), "the end of the run stores it: " + sandboxCalls);
    }

    @Test
    void aFailedRestoreLeavesTheWorkspaceAsItIs() {
        restores = false;
        leftByTheDeadNode("edit");
        rig.model.enqueue(text("checked"));

        rig.loop.resume(chatId, "go", new AgentLoop.Failover("node-a", 0, 3L), new Events(), () -> false, null);

        assertEquals("restore@3", sandboxCalls.get(0));
        assertTrue(resultOf("c0").contains(AgentLoop.INTERRUPTED_EDIT), resultOf("c0"));
    }

    @Test
    void aRunWhoseMessageWasNeverStoredStartsAgain() {
        rig.model.enqueue(text("answered"));
        Events events = new Events();

        rig.loop.resume(chatId, "hello", new AgentLoop.Failover("node-a", 0, null), events, () -> false, null);

        assertEquals(List.of("restarted"), failovers);
        assertEquals(List.of(false), changedAtStop, "a new run: nothing ran yet");
        assertTrue(hooks.contains(HookEvent.USER_PROMPT), "a new run: the prompt hook runs");
        assertEquals(2, log().size(), log().toString());
        assertTrue(log().toString().contains("hello") && log().toString().contains("answered"));
    }

    @Test
    void aRunWhoseAnswerWasStoredHasNothingToContinue() {
        ArrayNode m = log();
        m.addObject().put("role", "user").putArray("content").addObject().put("type", "text").put("text", "go");
        m.addObject().put("role", "assistant").putArray("content").addObject().put("type", "text").put("text", "done");
        rig.sessions.saveMessages(chatId, m);

        AgentLoop.Outcome o = rig.loop.resume(chatId, "go", new AgentLoop.Failover("node-a", 0, null), new Events(),
                () -> false, null);

        assertEquals(AgentLoop.Outcome.COMPLETED, o);
        assertEquals(0, rig.model.requests.size());
        assertEquals(List.of("finished"), failovers);
        assertEquals(List.of("run-end@2"), sandboxCalls, "the end of the run is stored in case the dead node did not");
    }

    @Test
    void aRunCutBetweenStepsAsksTheModelAgainFromTheLastOne() {
        ArrayNode m = log();
        m.addObject().put("role", "user").putArray("content").addObject().put("type", "text").put("text", "go");
        rig.sessions.saveMessages(chatId, m);
        rig.model.enqueue(text("answered"));

        rig.loop.resume(chatId, "go", new AgentLoop.Failover("node-a", 0, null), new Events(), () -> false, null);

        assertEquals(List.of("resumed"), failovers);
        assertEquals(2, log().size(), "the user message is not added twice: " + log());
    }
}
