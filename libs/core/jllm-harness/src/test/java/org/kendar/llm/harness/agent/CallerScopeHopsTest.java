package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.auth.CallerScope;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.context.noise.NoiseQualifier;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.permission.ToolClassifier;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** The caller scope reaches every model call: scope roots and each thread hop. */
class CallerScopeHopsTest {
    @TempDir
    Path base;

    private static String id() {
        HarnessPrincipal p = CallerScope.current();
        return p == null ? "none" : p.id();
    }

    /** Records the user of every simple completion. */
    private static final class Recording implements ModelClient {
        final List<String> users = new java.util.concurrent.CopyOnWriteArrayList<>();
        final String reply;

        Recording(String reply) {
            this.reply = reply;
        }

        @Override
        public ModelResponse complete(ModelRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String simpleComplete(String chatId, String system, String user, int maxTokens) {
            users.add(id());
            return reply;
        }
    }

    @Test
    void toolClassifierHopKeepsTheScope() {
        var m = new Recording("{\"verdict\":\"safe\",\"confidence\":0.99}");
        var c = new ToolClassifier(m, new ObjectMapper());
        CallerScope.run(HarnessPrincipal.of("ann"), () -> c.classify(null, "bash", null, base, "x"));
        c.classify(null, "bash", null, base, "x");
        assertEquals(List.of("ann", "none"), m.users);
    }

    @Test
    void noiseQualifierHopKeepsTheScope() {
        var m = new Recording("drop");
        var q = new NoiseQualifier(m, 5);
        CallerScope.run(HarnessPrincipal.of("ann"), () -> q.decide(null, "zork --flag", null));
        q.decide(null, "zork --flag", null);
        assertEquals(List.of("ann", "none"), m.users);
    }

    @Test
    void stuckJudgeHopKeepsTheScope() {
        var m = new Recording("{\"progress\":false,\"reason\":\"x\"}");
        var j = new StuckJudge(m, new ObjectMapper());
        CallerScope.run(HarnessPrincipal.of("ann"), () -> j.judge(null, "loop", new ObjectMapper().createArrayNode()));
        assertEquals(List.of("ann"), m.users);
    }

    private static RunRequest plainRun(String user, String agent) {
        return new RunRequest(user, agent, "S", "U", List.of(), null, null, "t", null, java.time.Duration.ofSeconds(30), null);
    }

    @Test
    void plainOneShotAndClassifyUseThePrincipalOfTheCall() throws Exception {
        var m = new Recording("ok");
        var fast = new Recording("ok");
        var o = new RunExecutor(new AgentCatalog(List.of()), null, null, m, fast);
        o.execute(plainRun("ann", null));
        o.execute(plainRun(null, "general"));
        o.classify("bob", "S", "U");
        assertEquals(List.of("ann", "none"), m.users);
        assertEquals(List.of("bob"), fast.users);
        assertNull(CallerScope.current(), "the caller's thread is left clean");
    }

    @Test
    void chatRunToolThreadAndSubAgentRunForTheChatOwner() throws Exception {
        Rig rig = new Rig(base);
        Map<String, String> seen = new ConcurrentHashMap<>();
        rig.register(tool("probe", "Misc", ToolKind.READ_ONLY, (c, in) -> {
            seen.put("tool", id());
            return "r";
        }));
        rig.model.handler = r -> {
            if (r.pinnedSystem().contains("subagent")) {
                seen.put("sub", id());
                return text("sub done");
            }
            seen.put("main" + r.messages().size(), id());
            return switch (r.messages().size()) {
                case 1 -> toolUse("p", "probe", "{}");
                case 3 -> toolUse("t", "task", "{\"prompts\":[\"p\"]}");
                default -> text("fin");
            };
        };
        var service = new AgentService(rig.loop, rig.sessions, rig.approvals, MAPPER, rig.config);
        String chat = rig.sessions.create("t", "ann").chatId();
        CountDownLatch done = new CountDownLatch(1);
        service.subscribe(chat, 0, e -> {
            if (e.type().equals("run_finished")) done.countDown();
        });
        // another user's scope active on the submitting thread must not leak into the run
        CallerScope.run(HarnessPrincipal.of("bob"), () -> service.start(chat, "go"));
        assertTrue(done.await(10, TimeUnit.SECONDS));

        assertEquals("ann", seen.get("main1"));
        assertEquals("ann", seen.get("tool"));
        assertEquals("ann", seen.get("main3"));
        assertEquals("ann", seen.get("sub"));
    }

    @Test
    void agentTaskRunsForTheChatOwnerNotForWhoeverCalls() {
        Rig rig = new Rig(base);
        AtomicReference<String> seen = new AtomicReference<>();
        rig.model.handler = r -> {
            seen.set(id());
            return text("done");
        };
        var def = new AgentDefinition("a", "d", List.of("x"), "p");
        var o = new RunExecutor(new AgentCatalog(List.of(def)), rig.sessions, () -> rig.loop.subAgents(), rig.model, null);
        CallerScope.run(HarnessPrincipal.of("bob"), () -> o.execute(new RunRequest("ann", "a", null, "go",
                List.of("*"), null, null, "t", null, java.time.Duration.ofSeconds(30), null)));
        assertEquals("ann", seen.get());
    }
}
