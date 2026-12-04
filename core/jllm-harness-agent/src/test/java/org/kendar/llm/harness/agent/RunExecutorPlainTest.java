package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunResult;
import org.kendar.llm.harness.run.RunStatus;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** The plain completion of {@link RunExecutor}: an explicit empty tool list. */
class RunExecutorPlainTest {
    private static ModelClient fake(String name, AtomicReference<String> seen) {
        return new ModelClient() {
            @Override public ModelResponse complete(ModelRequest request) { throw new UnsupportedOperationException(); }
            @Override public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                seen.set(system + "|" + user);
                return name;
            }
        };
    }

    private static RunRequest plain(String agent, String user) {
        return new RunRequest(user, agent, "Sys", "Hi", List.of(), null, null, "flow: t", null, Duration.ofSeconds(10), null);
    }

    @Test
    void usesAgentClientAndPromptOrTheDefault() {
        AtomicReference<String> own = new AtomicReference<>(), dflt = new AtomicReference<>();
        var writer = new AgentDefinition("writer", "w", List.of(), "Be polite.", false, fake("own", own), false, null, null);
        var m = new RunExecutor(new AgentCatalog(List.of(writer)), null, null, fake("default", dflt), null);
        RunResult r = m.execute(plain("writer", "ann"));
        assertEquals("own", r.text());
        assertEquals(RunStatus.OK, r.status());
        assertEquals("Be polite.\n\nSys|Hi", own.get());
        assertEquals("default", m.execute(plain("general", "ann")).text());
        assertEquals("Sys|Hi", dflt.get());
        assertThrows(IllegalArgumentException.class, () -> m.execute(plain("unknown", "ann")));
    }

    private static RunRequest withTools(String agent, List<String> tools) {
        return new RunRequest("ann", agent, null, "Hi", tools, null, null, null, null, Duration.ofSeconds(10), null);
    }

    /** The loop is reached when the runner is asked for; the marker exception tells the tests it was. */
    private static final class LoopReached extends RuntimeException {
    }

    private static RunExecutor executor(AtomicReference<String> plainSeen, List<AgentDefinition> agents) {
        return new RunExecutor(new AgentCatalog(agents), null, () -> { throw new LoopReached(); },
                fake("plain", plainSeen), null);
    }

    @Test
    void anAgentListsToolsOnlyWhenItsDefinitionDoes() {
        var m = executor(new AtomicReference<>(), List.of(new AgentDefinition("bare", "b", List.of(), "P"),
                new AgentDefinition("dev", "d", List.of("read_file"), "P")));
        assertFalse(m.agentListsTools(null));
        assertFalse(m.agentListsTools("general"));
        assertFalse(m.agentListsTools("bare"));
        assertTrue(m.agentListsTools("dev"));
        assertThrows(IllegalArgumentException.class, () -> m.agentListsTools("unknown"));
    }

    @Test
    void anExplicitToolListRunsTheLoopAndAnEmptyOneDoesNot() {
        AtomicReference<String> seen = new AtomicReference<>();
        var m = executor(seen, List.of());
        assertThrows(LoopReached.class, () -> m.execute(withTools("general", List.of("read_file"))));
        assertThrows(LoopReached.class, () -> m.execute(withTools("general", List.of("*"))));
        assertNull(seen.get(), "no plain completion was made");
        assertEquals("plain", m.execute(withTools("general", List.of())).text());
    }

    @Test
    void theCallRunsAsItsUserAndTheTimeoutCancelsIt() throws Exception {
        AtomicReference<HarnessPrincipal> seen = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        ModelClient slow = new ModelClient() {
            @Override public ModelResponse complete(ModelRequest request) { throw new UnsupportedOperationException(); }
            @Override public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                seen.set(CallerScope.current());
                started.countDown();
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
                return "late";
            }
        };
        var m = new RunExecutor(new AgentCatalog(List.of()), null, null, slow, null);
        RunResult r = m.execute(new RunRequest("ann", null, null, "Hi", List.of(), null, null, null, null,
                Duration.ofMillis(200), null));
        assertEquals(RunStatus.TIMEOUT, r.status());
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals("ann", seen.get().id());
        assertTrue(interrupted.await(5, java.util.concurrent.TimeUnit.SECONDS), "the call was cancelled");
    }
}
