package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.HarnessTestSupport.ScriptedModel;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** The opt-in {@code request_more_turns} tool: off by default, capped, refused for a caller's fixed budget. */
class TurnExtensionTest {

    @TempDir
    Path base;

    private Rig rig(boolean enabled, int maxExtensions, int perExtension, int maxTurns) {
        Rig rig = new Rig(base);
        rig.register(tool("ping", "G", ToolKind.READ_ONLY, (c, in) -> "pong"));
        rig.configure(c -> c.withMaxTurns(maxTurns).withLoop(new HarnessConfig.Loop(null, null, 10, false, null,
                new HarnessConfig.TurnExtension(enabled, maxExtensions, perExtension))));
        return rig;
    }

    private static List<String> results(Events ev) {
        return ev.ofType("tool_result").stream().map(n -> n.path("output").asText()).toList();
    }

    @Test
    void theToolIsNotOfferedUnlessEnabled() {
        Rig rig = rig(false, 3, 20, 5);
        String chat = rig.newChat();
        rig.model.enqueue(text("hi"));

        rig.loop.run(chat, "go", new Events(), () -> false, null);

        assertFalse(rig.model.requests.get(0).toolNames().contains("request_more_turns"));
    }

    @Test
    void theModelThatAsksForMoreTurnsGetsThemAndFinishes() {
        Rig rig = rig(true, 3, 20, 2);
        String chat = rig.newChat();
        // two turns allowed: ask on turn 1, then three more calls and the answer, which the old limit would stop
        rig.model.enqueue(toolUse("t1", "request_more_turns", "{\"turns\":5,\"reason\":\"more files\"}"),
                toolUse("t2", "ping", "{}"), toolUse("t3", "ping", "{}"), text("finished"));
        Events ev = new Events();

        var outcome = rig.loop.run(chat, "go", ev, () -> false, null);

        assertEquals(AgentLoop.Outcome.COMPLETED, outcome);
        assertTrue(rig.model.requests.get(0).toolNames().contains("request_more_turns"));
        assertTrue(results(ev).get(0).startsWith("Granted 5 more turns"), results(ev).toString());
        assertEquals(1, ev.ofType("turns_extended").size());
        assertEquals(7, ev.ofType("turns_extended").get(0).path("limit").asInt());
    }

    @Test
    void aRequestOverThePerExtensionCapIsCutDown() {
        Rig rig = rig(true, 3, 4, 3);
        String chat = rig.newChat();
        rig.model.enqueue(toolUse("t1", "request_more_turns", "{\"turns\":1000,\"reason\":\"x\"}"), text("done"));
        Events ev = new Events();

        rig.loop.run(chat, "go", ev, () -> false, null);

        assertTrue(results(ev).get(0).startsWith("Granted 4 more turns"), results(ev).toString());
        assertEquals(7, ev.ofType("turns_extended").get(0).path("limit").asInt());
    }

    @Test
    void thereAreNoMoreExtensionsThanTheCapAndTheRunEndsAtTheLimit() {
        Rig rig = rig(true, 1, 2, 2);
        String chat = rig.newChat();
        rig.model.enqueue(toolUse("t1", "request_more_turns", "{\"turns\":2,\"reason\":\"a\"}"),
                toolUse("t2", "request_more_turns", "{\"turns\":2,\"reason\":\"b\"}"),
                toolUse("t3", "ping", "{}"), toolUse("t4", "ping", "{}"), text("never"));
        Events ev = new Events();

        var outcome = rig.loop.run(chat, "go", ev, () -> false, null);

        assertTrue(results(ev).get(0).startsWith("Granted 2"), results(ev).toString());
        assertTrue(results(ev).get(1).contains("No more extensions"), results(ev).toString());
        assertEquals(AgentLoop.Outcome.MAX_TURNS, outcome, "2 + 2 turns: the fifth never starts");
        assertEquals(1, ev.ofType("turns_extended").size());
    }

    @Test
    void aCallersFixedTurnBudgetIsNotTheModelsToRaise() {
        ScriptedModel model = new ScriptedModel().enqueue(
                toolUse("t1", "request_more_turns", "{\"turns\":5,\"reason\":\"x\"}"),
                toolUse("t2", "ping", "{}"), text("never"));
        AgentHarness h = new AgentHarnessBuilder().modelClient(model)
                .config(config(base).withLoop(new HarnessConfig.Loop(null, null, 10, false, null,
                        new HarnessConfig.TurnExtension(true, 3, 20))))
                .tools(List.of(tool("ping", "G", ToolKind.READ_ONLY, (c, in) -> "pong"))).build();

        RunResult r = h.execute(RunRequest.of(null, "general", "go", 2, Duration.ofSeconds(30)));

        assertEquals(RunStatus.TURN_LIMIT, r.status());
        assertEquals(2, r.turns());
        assertEquals("request_more_turns", r.toolCalls().get(0).tool(), "asked, and the budget stayed as it was");
    }

    @Test
    void theCapsMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> new HarnessConfig.TurnExtension(true, 0, 5));
        assertThrows(IllegalArgumentException.class, () -> new HarnessConfig.TurnExtension(true, 3, 0));
        assertFalse(HarnessConfig.TurnExtension.defaults().enabled());
    }
}
