package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;
import org.kendar.llm.harness.run.ToolLimit;
import org.kendar.llm.harness.tools.ToolCatalog;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/**
 * The flow's tool limit ({@link ToolLimit}) is enforced where the role's tool filter is: a tool outside it is not offered
 * to the model, not dispatched, not offered to a sub-agent, and refused for the calls of a script.
 */
class FlowToolLimitTest {
    @TempDir
    Path base;

    private final AtomicInteger alphaRuns = new AtomicInteger();
    private final AtomicInteger betaRuns = new AtomicInteger();
    private final AtomicInteger googleRuns = new AtomicInteger();

    private Rig rig() {
        Rig rig = new Rig(base);
        rig.register(tool("alpha", "Misc", ToolKind.READ_ONLY, (c, i) -> {
            alphaRuns.incrementAndGet();
            return "a";
        }), tool("beta", "Misc", ToolKind.READ_ONLY, (c, i) -> {
            betaRuns.incrementAndGet();
            return "b";
        }), tool("google_search", "Misc", ToolKind.READ_ONLY, (c, i) -> {
            googleRuns.incrementAndGet();
            return "g";
        }));
        return rig;
    }

    private static RunRequest request(ToolLimit limit) {
        return new RunRequest("ann", "worker", null, "go", List.of("*"), null, RunRequest.Approvals.DENY, "flow: t 1", null,
                Duration.ofSeconds(30), limit);
    }

    private RunExecutor executor(Rig rig) {
        var def = new AgentDefinition("worker", "d", List.of(), "Work.");
        return new RunExecutor(new AgentCatalog(List.of(def)), rig.sessions, () -> rig.loop.subAgents(), rig.model, null);
    }

    @Test
    void aToolOutsideTheLimitIsNeitherOfferedNorRun() {
        Rig rig = rig();
        rig.model.enqueue(toolUse("t1", "beta", "{}"), toolUse("t2", "alpha", "{}"), text("done"));

        RunResult r = executor(rig).execute(request(ToolLimit.of(List.of("alpha", "task"), null)));

        List<String> offered = rig.model.requests.get(0).toolNames();
        assertTrue(offered.contains("alpha"), offered.toString());
        assertFalse(offered.contains("beta"), offered.toString());
        assertEquals(0, betaRuns.get(), "dispatch refuses a tool the model names although it was not offered");
        assertEquals(1, alphaRuns.get());
        assertNotEquals(RunResult.Outcome.OK, r.toolCalls().get(0).outcome(), "the call outside the limit did not succeed");
        assertEquals(RunResult.Outcome.OK, r.toolCalls().get(1).outcome());
    }

    @Test
    void theUsersSwitchesNarrowWhatTheLimitAllows() {
        Rig rig = rig();
        rig.model.enqueue(toolUse("t1", "alpha", "{}"), toolUse("t2", "beta", "{}"), text("done"));

        executor(rig).execute(request(ToolLimit.of(List.of("*"), List.of("alpha"))));

        assertFalse(rig.model.requests.get(0).toolNames().contains("alpha"));
        assertTrue(rig.model.requests.get(0).toolNames().contains("beta"));
        assertEquals(0, alphaRuns.get());
        assertEquals(1, betaRuns.get());
    }

    @Test
    void theGoogleToolsAreCoveredLikeAnyOther() {
        Rig rig = rig();
        rig.model.enqueue(toolUse("t1", "google_search", "{}"), text("done"));

        executor(rig).execute(request(ToolLimit.of(List.of("*"), List.of("google_*"))));

        assertFalse(rig.model.requests.get(0).toolNames().contains("google_search"));
        assertEquals(0, googleRuns.get());
    }

    @Test
    void noLimitOffersEverything() {
        Rig rig = rig();
        rig.model.enqueue(toolUse("t1", "beta", "{}"), text("done"));

        executor(rig).execute(request(null));

        assertEquals(1, betaRuns.get());
    }

    @Test
    void theLimitEndsWithTheRun() {
        Rig rig = rig();
        String chat = rig.newChat();
        var offer = rig.loop.toolExecutor().offer;
        offer.limited(chat, ToolLimit.of(List.of("alpha"), null), () -> {
            assertTrue(offer.runAllows(chat, "alpha"));
            assertFalse(offer.runAllows(chat, "beta"));
            return null;
        });
        assertTrue(offer.runAllows(chat, "beta"), "the chat is back to the role's tools");
    }

    @Test
    void aSubAgentOfTheRunSeesAndRunsOnlyWhatTheLimitAllows() {
        Rig rig = rig();
        java.util.concurrent.atomic.AtomicReference<List<String>> subOffered = new java.util.concurrent.atomic.AtomicReference<>();
        rig.model.handler = r -> {
            boolean sub = r.pinnedSystem().contains("subagent");
            if (!sub) {
                return r.messages().size() == 1 ? toolUse("t1", "task", "{\"prompts\":[\"dig\"]}") : text("merged");
            }
            if (r.messages().size() == 1) {
                List<String> offered = r.tools().stream().map(t -> t.name()).toList();
                subOffered.set(offered);
                return toolUse("s", "beta", "{}");
            }
            return text("sub done");
        };

        executor(rig).execute(request(ToolLimit.of(List.of("alpha", "task"), null)));

        assertNotNull(subOffered.get(), "the sub-agent ran");
        assertTrue(subOffered.get().contains("alpha"), subOffered.get().toString());
        assertFalse(subOffered.get().contains("beta"), "the sub-agent is not offered " + subOffered.get());
        assertEquals(0, betaRuns.get(), "the sub-agent cannot dispatch a tool outside the limit");
    }

    @Test
    void aScriptCallOutsideTheLimitIsRefusedAndOneInsideRuns() {
        Rig rig = rig();
        String chat = rig.newChat();
        var executor = rig.loop.toolExecutor();
        LoopRunScope scope = executor.scope(PermissionMode.DEFAULT, new Events(), () -> false, RunAttendance.UNATTENDED,
                null, new RunBudget(10, 1));
        scope.byName = Map.of("alpha", rig.registered.get(0), "beta", rig.registered.get(1));
        ToolContext ctx = new ToolContext(chat, base, base, false, null, PermissionMode.DEFAULT, null, null);
        JsonNode none = MAPPER.createObjectNode();

        executor.offer.limited(chat, ToolLimit.of(List.of("alpha"), null), () -> {
            assertEquals("a", scope.invoke(ctx, "alpha", none));
            var e = assertThrows(ToolCatalog.ToolCallException.class, () -> scope.invoke(ctx, "beta", none));
            assertTrue(e.getMessage().contains("Not available in this flow"), e.getMessage());
            return null;
        });
        assertEquals(0, betaRuns.get());
        assertEquals(1, alphaRuns.get());
        assertEquals("b", scope.invoke(ctx, "beta", none), "outside a limited run the script is not narrowed");
    }

    @Test
    void anUnattendedRunIsNarrowedTheSameWay() {
        Rig rig = rig();
        rig.model.enqueue(toolUse("t1", "beta", "{}"), text("went on without it"));
        RunRequest req = new RunRequest("ann", "worker", null, "go", List.of("*"), null, RunRequest.Approvals.DENY,
                "flow: t 2", null, Duration.ofSeconds(30), ToolLimit.of(List.of("alpha"), null));

        RunResult r = executor(rig).execute(req);

        assertEquals(RunStatus.OK, r.status());
        assertEquals("went on without it", r.text());
        assertEquals(0, betaRuns.get());
    }
}
