package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.HarnessTestSupport.ScriptedModel;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.permission.ToolPermission;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** {@code AgentHarness.execute}: one synchronous run and its statuses. */
class RunExecuteTest {

    @TempDir
    Path base;

    private final AtomicInteger runs = new AtomicInteger();

    private HarnessTool pay() {
        return tool("pay", "Files", ToolKind.FILE_EDIT, (c, in) -> {
            runs.incrementAndGet();
            return "paid";
        });
    }

    private HarnessTool ping() {
        return tool("ping", "G", ToolKind.READ_ONLY, (c, in) -> "pong");
    }

    private AgentHarnessBuilder builder(ScriptedModel model, HarnessConfig config, List<HarnessTool> tools) {
        return new AgentHarnessBuilder().modelClient(model).config(config).tools(tools);
    }

    private AgentHarness asRole(ScriptedModel model, Role role, List<HarnessTool> tools) {
        var policy = role.policy();
        return builder(model, config(base), tools).userPolicyResolver(p -> policy)
                .principalDirectory(id -> new HarnessPrincipal(id, Set.of(role.name()), Map.of())).build();
    }

    private static RunRequest req(String user, String prompt, Integer maxTurns) {
        return RunRequest.of(user, null, prompt, maxTurns, Duration.ofSeconds(30));
    }

    @Test
    void aFinishedRunIsOkWithItsAnswerUsageTurnsAndToolCalls() {
        ScriptedModel model = new ScriptedModel().enqueue(toolUse("t1", "ping", "{}"), text("the answer"));
        AgentHarness h = builder(model, config(base), List.of(ping())).build();

        RunResult r = h.execute(RunRequest.of(null, "general", "go", null, Duration.ofSeconds(30)));

        assertEquals(RunStatus.OK, r.status());
        assertEquals("the answer", r.text());
        assertEquals(2, r.turns());
        assertEquals(List.of(new RunResult.ToolCall("ping", RunResult.Outcome.OK, false)), r.toolCalls());
        assertTrue(r.usage().inputTokens() > 0, "the tokens are reported");
    }

    @Test
    void theTurnBudgetEndsTheRunWithTurnLimit() {
        ScriptedModel model = new ScriptedModel().enqueue(toolUse("t1", "ping", "{}"), toolUse("t2", "ping", "{}"),
                toolUse("t3", "ping", "{}"), text("never"));
        AgentHarness h = builder(model, config(base), List.of(ping())).build();

        RunResult r = h.execute(RunRequest.of(null, "general", "go", 2, Duration.ofSeconds(30)));

        assertEquals(RunStatus.TURN_LIMIT, r.status());
        assertEquals(2, r.turns());
        assertEquals(2, r.toolCalls().size());
    }

    @Test
    void theWallClockTimeoutCancelsTheRunWithTimeout() {
        HarnessTool hang = tool("hang", "G", ToolKind.READ_ONLY, (c, in) -> {
            Thread.sleep(30_000);
            return "late";
        });
        ScriptedModel model = new ScriptedModel().enqueue(toolUse("t1", "hang", "{}"), text("never"));
        AgentHarness h = builder(model, config(base), List.of(hang)).build();

        long t0 = System.nanoTime();
        RunResult r = h.execute(RunRequest.of(null, "general", "go", null, Duration.ofMillis(300)));

        assertEquals(RunStatus.TIMEOUT, r.status());
        assertTrue(Duration.ofNanos(System.nanoTime() - t0).toSeconds() < 20, "returned long before the tool ended");
    }

    @Test
    void aRunThatCannotGoOnAfterADenialIsDenied() {
        Role night = new Role("night", List.of("pay"), false, "whitelist", true,
                Map.of("pay", ToolPermission.ASK), Map.of());
        // the only call asks, nobody can answer, the model has nothing else to do
        ScriptedModel model = new ScriptedModel().enqueue(toolUse("t1", "pay", "{}"), text("I could not pay"));
        AgentHarness h = asRole(model, night, List.of(pay()));

        RunResult r = h.execute(req("ann", "pay", null));

        assertEquals(RunStatus.DENIED, r.status());
        assertEquals(0, runs.get());
        assertEquals(List.of(new RunResult.ToolCall("pay", RunResult.Outcome.DENIED, false)), r.toolCalls());
    }

    @Test
    void aRunThatRecoversAfterADeniedCallStaysOkAndListsTheDenial() {
        Role night = new Role("night", List.of("pay", "ping"), false, "whitelist", true,
                Map.of("pay", ToolPermission.ASK), Map.of());
        ScriptedModel model = new ScriptedModel().enqueue(toolUse("t1", "pay", "{}"), toolUse("t2", "ping", "{}"),
                text("done anyway"));
        AgentHarness h = asRole(model, night, List.of(pay(), ping()));

        RunResult r = h.execute(req("ann", "go", null));

        assertEquals(RunStatus.OK, r.status());
        assertEquals("done anyway", r.text());
        assertEquals(List.of(RunResult.Outcome.DENIED, RunResult.Outcome.OK),
                r.toolCalls().stream().map(RunResult.ToolCall::outcome).toList());
    }

    @Test
    void aWhitelistedUserRunsItsToolsWithoutAnyQuestion() {
        Role night = new Role("night", List.of("pay"), false, "whitelist", true, Map.of(), Map.of());
        ScriptedModel model = new ScriptedModel().enqueue(toolUse("t1", "pay", "{}"), text("paid it"));
        AgentHarness h = asRole(model, night, List.of(pay(), ping()));

        RunResult r = h.execute(req("ann", "go", null));

        assertEquals(RunStatus.OK, r.status());
        assertEquals(1, runs.get());
        // the chat is a fresh one that belongs to the user
        assertTrue(h.sessions().list("ann").stream().anyMatch(c -> c.title().startsWith("run: go")));
    }

    @Test
    void aWhitelistedUserCannotRunAToolOutsideTheList() {
        Role night = new Role("night", List.of("ping"), false, "whitelist", true, Map.of(), Map.of());
        ScriptedModel model = new ScriptedModel().enqueue(toolUse("t1", "pay", "{}"), text("gave up"));
        AgentHarness h = asRole(model, night, List.of(pay(), ping()));

        RunResult r = h.execute(req("ann", "go", null));

        assertEquals(0, runs.get(), "the tool outside the whitelist never ran");
        assertEquals(RunResult.Outcome.ERROR, r.toolCalls().get(0).outcome());
    }

    @Test
    void aModelFailureIsAnError() {
        ScriptedModel model = new ScriptedModel();
        model.handler = r -> {
            throw new IllegalStateException("model exploded");
        };
        AgentHarness h = builder(model, config(base), List.of(ping())).build();

        RunResult r = h.execute(RunRequest.of(null, "general", "go", null, Duration.ofSeconds(30)));

        assertEquals(RunStatus.ERROR, r.status());
        assertFalse(r.text().isBlank());
    }

    @Test
    void theRequestIsValidated() {
        assertThrows(IllegalArgumentException.class, () -> RunRequest.of(null, null, "go", null, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> RunRequest.of("ann", null, " ", null, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> RunRequest.of("ann", null, "go", 0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> RunRequest.of("ann", null, "go", null, null));
        assertThrows(IllegalArgumentException.class, () -> RunRequest.of("ann", null, "go", null, Duration.ZERO));
        ScriptedModel model = new ScriptedModel();
        AgentHarness h = builder(model, config(base), List.of(ping())).build();
        assertThrows(IllegalArgumentException.class,
                () -> h.execute(RunRequest.of(null, "nobody", "go", null, Duration.ofSeconds(1))));
    }
}
