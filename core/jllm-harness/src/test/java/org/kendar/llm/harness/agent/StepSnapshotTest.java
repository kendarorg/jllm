package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.sandbox.DirLayout;
import org.kendar.llm.harness.sandbox.LocalSandboxExecutor;
import org.kendar.llm.harness.sandbox.SnapshotOutcome;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/**
 * Workspace snapshots between tool calls: after a round in which a tool that may change files ran (file edits, the
 * shell, anything not read-only), never after a read-only round, again at the end of the run when a round could not
 * take one, and with the step (the message count) it belongs to.
 */
class StepSnapshotTest {

    @TempDir
    Path base;
    Rig rig;
    String chatId;
    final List<String> taken = Collections.synchronizedList(new ArrayList<>());
    volatile SnapshotOutcome answer = SnapshotOutcome.TAKEN;
    final List<String> lags = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        rig = new Rig(base, new org.kendar.llm.harness.HarnessMetrics() {
            @Override public void modelCall(String user, java.time.Duration d, String outcome) { }
            @Override public void tokens(String user, org.kendar.llm.harness.llm.Usage u) { }
            @Override public void toolCall(String tool, String outcome, java.time.Duration d) { }
            @Override public void turn() { }
            @Override public void compaction(int tier) { }
            @Override public void approval(String kind, boolean approved) { }

            @Override
            public void snapshotLag(String outcome, java.time.Duration lag) {
                assertFalse(lag.isNegative());
                lags.add(outcome);
            }
        });
        rig.sandbox(new LocalSandboxExecutor(DirLayout.of(rig.config)) {
            @Override
            public SnapshotOutcome snapshot(String chat, long step, String reason) {
                taken.add(reason + "@" + step);
                return answer;
            }
        });
        rig.register(tool("look", "G", ToolKind.READ_ONLY, (c, in) -> "seen"));
        rig.register(tool("edit", "G", ToolKind.FILE_EDIT, (c, in) -> "edited"));
        rig.register(tool("run", "G", ToolKind.OTHER, (c, in) -> "ran"));
        chatId = rig.newChat();
    }

    private int messages() {
        return rig.sessions.messages(rig.sessions.get(chatId)).size();
    }

    @Test
    void aReadOnlyRoundTakesNoSnapshot() {
        rig.model.enqueue(toolUse("1", "look", "{}"), text("done"));
        rig.loop.run(chatId, "look", new Events(), () -> false, null);
        assertEquals(List.of(), taken);
    }

    @Test
    void anEditingRoundTakesOneWithItsStepAndTheEndOfTheRunHasNothingLeft() {
        rig.model.enqueue(toolUse("1", "edit", "{}"), toolUse("2", "look", "{}"), text("done"));
        rig.loop.run(chatId, "edit", new Events(), () -> false, null);
        // the user message, the tool call and its result: step 3
        assertEquals(List.of("step@3"), taken);
        assertEquals(List.of("taken"), lags);
    }

    @Test
    void theShellCountsAsChanging() {
        rig.model.enqueue(toolUse("1", "run", "{}"), text("done"));
        rig.loop.run(chatId, "run", new Events(), () -> false, null);
        assertEquals(List.of("step@3"), taken);
    }

    @Test
    void aBusyContainerIsTriedAgainAtTheEndOfTheRun() {
        answer = SnapshotOutcome.BUSY;
        rig.model.enqueue(toolUse("1", "edit", "{}"), text("done"));
        rig.loop.run(chatId, "edit", new Events(), () -> false, null);
        assertEquals(List.of("step@3", "run-end@" + messages()), taken);
        assertEquals(List.of("busy", "busy"), lags, "each attempt is measured");
        taken.clear();
        // the end of the run cleared it: the next run with no changes takes nothing
        rig.model.enqueue(text("hi"));
        rig.loop.run(chatId, "hello", new Events(), () -> false, null);
        assertEquals(List.of(), taken);
    }

    @Test
    void perStepOffLeavesItToTheEndOfTheRun() {
        answer = SnapshotOutcome.NONE; // what a runner with per-step snapshots off answers
        rig.model.enqueue(toolUse("1", "edit", "{}"), toolUse("2", "edit", "{}"), text("done"));
        rig.loop.run(chatId, "edit", new Events(), () -> false, null);
        assertEquals(List.of("step@3", "step@5", "run-end@" + messages()), taken);
        assertEquals(List.of(), lags, "a runner that keeps no snapshots is not measured");
    }

    @Test
    void aFailingSnapshotDoesNotFailTheRun() {
        rig.sandbox(new LocalSandboxExecutor(DirLayout.of(rig.config)) {
            @Override
            public SnapshotOutcome snapshot(String chat, long step, String reason) {
                taken.add(reason);
                throw new IllegalStateException("store down");
            }
        });
        rig.register(tool("edit", "G", ToolKind.FILE_EDIT, (c, in) -> "edited"));
        rig.model.enqueue(toolUse("1", "edit", "{}"), text("done"));
        assertEquals(AgentLoop.Outcome.COMPLETED, rig.loop.run(chatId, "edit", new Events(), () -> false, null));
        assertEquals(List.of("step"), taken);
    }
}
