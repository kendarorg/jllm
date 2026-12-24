package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.hooks.Hooks;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.state.InMemoryStateStore;
import org.kendar.llm.harness.todo.TodoStore;
import org.kendar.llm.harness.todo.TodoTools;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** Frozen verification settings, structured completion, cancel handling and plan-first mode of the loop. */
class LoopHardeningTest {

    @TempDir
    Path base;
    Rig rig;
    String chatId;

    @BeforeEach
    void setUp() {
        rig = new Rig(base);
        chatId = rig.newChat();
    }

    private void loop(java.util.function.UnaryOperator<HarnessConfig.Loop> change) {
        rig.configure(c -> c.withLoop(change.apply(c.loop())));
    }

    private static HarnessConfig.Loop structured(HarnessConfig.Loop l, int retries) {
        return new HarnessConfig.Loop(l.stuck(), l.verify(), l.innerCallsPerTurn(), l.planFirst(),
                new HarnessConfig.Completion(true, retries), l.turnExtension());
    }

    private static HarnessConfig.Loop planFirst(HarnessConfig.Loop l) {
        return new HarnessConfig.Loop(l.stuck(), l.verify(), l.innerCallsPerTurn(), true, l.completion(), l.turnExtension());
    }

    private AtomicInteger stopHook(HookResult result) {
        AtomicInteger runs = new AtomicInteger();
        Hooks h = new Hooks();
        h.add(HookEvent.STOP, ctx -> {
            runs.incrementAndGet();
            return result;
        });
        rig.hooks = h;
        rig.loop = rig.loopWith(rig.model);
        return runs;
    }

    // ── (a) frozen verification settings ─────────────────────────────────────────────────────────

    @Test
    void unchangedVerificationSettingsLetTheRunComplete() {
        rig.verificationDigest(() -> "same");
        rig.model.enqueue(text("done"));
        assertEquals(AgentLoop.Outcome.COMPLETED, rig.loop.run(chatId, "go", new Events(), () -> false, null));
    }

    @Test
    void verificationSettingsThatChangedDuringTheRunMakeItUnverified() {
        AtomicInteger reads = new AtomicInteger();
        rig.verificationDigest(() -> "v" + reads.incrementAndGet()); // read at the start, again at the stop
        AtomicInteger runs = stopHook(HookResult.allow());
        rig.model.enqueue(text("done"));
        Events ev = new Events();

        assertEquals(AgentLoop.Outcome.UNVERIFIED, rig.loop.run(chatId, "go", ev, () -> false, null));

        assertEquals(1, ev.ofType("verification_drift").size());
        assertEquals(0, runs.get(), "the check is not trusted: it does not run");
        assertTrue(ev.ofType("warning").stream().anyMatch(w -> w.path("message").asText().contains("not verified")));
    }

    // ── (b) structured completion ────────────────────────────────────────────────────────────────

    @Test
    void parseAcceptsPlainFencedAndEmbeddedJson() {
        var m = MAPPER;
        assertEquals("done", CompletionResult.parse("{\"status\":\"done\",\"summary\":\"ok\"}", m).status());
        assertEquals("needs_input", CompletionResult.parse("```json\n{\"status\":\"Needs_Input\",\"summary\":\"which?\"}\n```", m).status());
        assertEquals("error", CompletionResult.parse("Result: {\"status\":\"error\",\"summary\":\"boom\"} bye", m).status());
        assertEquals("ok", CompletionResult.parse("{\"status\":\"done\",\"summary\":\"ok\",\"extra\":1}", m).summary());
    }

    @Test
    void parseRefusesMalformedResults() {
        var m = MAPPER;
        assertNull(CompletionResult.parse(null, m));
        assertNull(CompletionResult.parse("all done", m));
        assertNull(CompletionResult.parse("{\"status\":\"done\"}", m));
        assertNull(CompletionResult.parse("{\"status\":\"done\",\"summary\":\"  \"}", m));
        assertNull(CompletionResult.parse("{\"status\":\"finished\",\"summary\":\"x\"}", m));
        assertNull(CompletionResult.parse("{\"status\":1,\"summary\":\"x\"}", m));
        assertNull(CompletionResult.parse("[{\"status\":\"done\",\"summary\":\"x\"}]", m));
        assertNull(CompletionResult.parse("{\"status\":\"done\",\"summary\":", m));
    }

    @Test
    void aMalformedResultIsSentBackThenAccepted() {
        loop(l -> structured(l, 2));
        rig.model.enqueue(text("I am done"), text("{\"status\":\"done\",\"summary\":\"fixed it\"}"));
        Events ev = new Events();

        assertEquals(AgentLoop.Outcome.COMPLETED, rig.loop.run(chatId, "go", ev, () -> false, null));

        assertEquals(2, rig.model.requests.size());
        assertEquals(1, ev.ofType("completion_refused").size());
        JsonNode c = ev.ofType("completion").get(0);
        assertEquals("done", c.path("status").asText());
        assertEquals("fixed it", c.path("summary").asText());
        assertFalse(c.path("verified").asBoolean());
        assertFalse(c.path("tainted").asBoolean());
        assertTrue(rig.model.requests.get(0).extra().contains("\"status\""), "the format is told to the model");
        String note = rig.sessions.messages(rig.sessions.get(chatId)).toString();
        assertTrue(note.contains("[harness: invalid result] Your final message is not a valid result (1/2)"), note);
    }

    @Test
    void malformedResultsBeyondTheRetriesFailTheRun() {
        loop(l -> structured(l, 1));
        for (int i = 0; i < 5; i++) rig.model.enqueue(text("no json " + i));
        Events ev = new Events();

        assertEquals(AgentLoop.Outcome.FAILED, rig.loop.run(chatId, "go", ev, () -> false, null));

        assertEquals(2, rig.model.requests.size());
        assertTrue(ev.ofType("completion").isEmpty());
    }

    @Test
    void theSummaryIsMarkedTaintedWhenUntrustedOutputIsInTheContext() {
        loop(l -> structured(l, 0));
        rig.register(tool("page", "Web", ToolKind.READ_ONLY, (c, in) -> {
            rig.loop.taint().taint(c.chatId(), c.toolUseId()); // as the sanitizer does for flagged output
            return "outside content";
        }));
        rig.model.enqueue(toolUse("tu-1", "page", "{}"), text("{\"status\":\"done\",\"summary\":\"as the page said\"}"));
        Events ev = new Events();

        rig.loop.run(chatId, "go", ev, () -> false, null);

        assertTrue(ev.ofType("completion").get(0).path("tainted").asBoolean());
    }

    @Test
    void doneIsStillVerifiedByTheStopCheckAndTheOtherStatusesAreNot() {
        loop(l -> structured(l, 0));
        AtomicInteger runs = stopHook(HookResult.continueWith("tests fail"));
        rig.model.enqueue(text("{\"status\":\"needs_input\",\"summary\":\"which file?\"}"));
        assertEquals(AgentLoop.Outcome.COMPLETED, rig.loop.run(chatId, "go", new Events(), () -> false, null));
        assertEquals(0, runs.get());

        rig.model.enqueue(text("{\"status\":\"error\",\"summary\":\"cannot\"}"));
        assertEquals(AgentLoop.Outcome.FAILED, rig.loop.run(chatId, "again", new Events(), () -> false, null));
        assertEquals(0, runs.get());

        rig.model.enqueue(text("{\"status\":\"done\",\"summary\":\"all good\"}"),
                text("{\"status\":\"done\",\"summary\":\"fixed\"}"));
        stopHook(HookResult.allow());
        assertEquals(AgentLoop.Outcome.COMPLETED, rig.loop.run(chatId, "third", new Events(), () -> false, null));
    }

    @Test
    void structuredCompletionIsOffByDefault() {
        rig.model.enqueue(text("plain text"));
        Events ev = new Events();
        assertEquals(AgentLoop.Outcome.COMPLETED, rig.loop.run(chatId, "go", ev, () -> false, null));
        assertTrue(ev.ofType("completion").isEmpty());
        assertFalse(rig.model.requests.get(0).extra().contains("\"status\""));
    }

    // ── (c) a cancel is not a failure ────────────────────────────────────────────────────────────

    @Test
    void aCancelWhileTheStopCheckRunsIsNeitherAnAttemptNorEvidence() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Hooks h = new Hooks();
        h.add(HookEvent.STOP, ctx -> {
            cancelled.set(true); // the user cancels while the check runs; its output is the kill
            return HookResult.continueWith("killed: exit code 137");
        });
        rig.hooks = h;
        rig.loop = rig.loopWith(rig.model);
        rig.model.enqueue(text("done"), text("never"));
        Events ev = new Events();

        assertEquals(AgentLoop.Outcome.CANCELLED, rig.loop.run(chatId, "go", ev, cancelled::get, null));

        assertEquals(1, rig.model.requests.size());
        assertTrue(ev.ofType("verify_failed").isEmpty());
        assertFalse(rig.sessions.messages(rig.sessions.get(chatId)).toString().contains("killed"));
    }

    @Test
    void aCancelBeforeAnyTurnCallsNoModel() {
        rig.model.enqueue(text("never"));
        assertEquals(AgentLoop.Outcome.CANCELLED, rig.loop.run(chatId, "go", new Events(), () -> true, null));
        assertTrue(rig.model.requests.isEmpty());
    }

    @Test
    void cancelledToolResultsDoNotCountForTheStuckDetector() {
        rig.register(tool("t", "G", ToolKind.READ_ONLY, (c, in) -> "same"));
        AtomicBoolean cancelled = new AtomicBoolean();
        // three identical calls would be a loop; the cancel comes with the third
        for (int i = 0; i < 3; i++) rig.model.enqueue(toolUse("c" + i, "t", "{}"));
        rig.register(tool("cancel", "G", ToolKind.READ_ONLY, (c, in) -> {
            cancelled.set(true);
            return "x";
        }));
        rig.model.enqueue(toolUse("c9", "cancel", "{}"));
        Events ev = new Events();
        AgentLoop.Outcome o = rig.loop.run(chatId, "go", ev, cancelled::get, null);
        assertEquals(AgentLoop.Outcome.CANCELLED, o);
        assertTrue(ev.ofType("stuck").stream().noneMatch(s -> "stop".equals(s.path("action").asText())));
    }

    // ── (e) plan first ───────────────────────────────────────────────────────────────────────────

    private AtomicInteger planFirstRig() {
        loop(LoopHardeningTest::planFirst);
        rig.harnessTools(TodoTools.create(new TodoStore(new InMemoryStateStore(), MAPPER), MAPPER, false));
        AtomicInteger writes = new AtomicInteger();
        rig.register(tool("w", "Files", ToolKind.FILE_EDIT, (c, in) -> {
            writes.incrementAndGet();
            return "written";
        }));
        rig.register(tool("r", "Files", ToolKind.READ_ONLY, (c, in) -> "read"));
        rig.sessions.setMode(chatId, PermissionMode.AUTO);
        return writes;
    }

    @Test
    void aChangeBeforeThePlanIsDeniedWithAnInstruction() {
        AtomicInteger writes = planFirstRig();
        rig.model.enqueue(toolUse("a", "r", "{}"), toolUse("b", "w", "{}"),
                toolUse("c", "todo_write", "{\"todos\":[{\"content\":\"step\",\"status\":\"pending\"}]}"),
                toolUse("d", "w", "{}"), text("done"));
        Events ev = new Events();

        assertEquals(AgentLoop.Outcome.COMPLETED, rig.loop.run(chatId, "go", ev, () -> false, null));

        List<JsonNode> results = ev.ofType("tool_result");
        assertFalse(results.get(0).path("isError").asBoolean(), "reads are free");
        assertTrue(results.get(1).path("isError").asBoolean());
        assertTrue(results.get(1).path("output").asText().contains("Call todo_write"), results.get(1).toString());
        assertFalse(results.get(2).path("isError").asBoolean());
        assertFalse(results.get(3).path("isError").asBoolean());
        assertEquals(1, writes.get(), "only the call after the plan ran");
    }

    @Test
    void planFirstIsOffByDefault() {
        AtomicInteger writes = new AtomicInteger();
        rig.register(tool("w", "Files", ToolKind.FILE_EDIT, (c, in) -> {
            writes.incrementAndGet();
            return "written";
        }));
        rig.sessions.setMode(chatId, PermissionMode.AUTO);
        rig.model.enqueue(toolUse("b", "w", "{}"), text("done"));
        rig.loop.run(chatId, "go", new Events(), () -> false, null);
        assertEquals(1, writes.get());
    }

    @Test
    void aNewRunNeedsANewPlan() {
        AtomicInteger writes = planFirstRig();
        rig.model.enqueue(toolUse("c", "todo_write", "{\"todos\":[{\"content\":\"s\",\"status\":\"pending\"}]}"),
                toolUse("d", "w", "{}"), text("done"), toolUse("e", "w", "{}"), text("done again"));
        rig.loop.run(chatId, "first", new Events(), () -> false, null);
        Events second = new Events();
        rig.loop.run(chatId, "second", second, () -> false, null);
        assertEquals(1, writes.get());
        assertTrue(second.ofType("tool_result").get(0).path("isError").asBoolean());
    }
}
