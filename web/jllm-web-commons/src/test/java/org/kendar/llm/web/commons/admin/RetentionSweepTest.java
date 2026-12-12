package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.sandbox.ChatDirLayout;
import org.kendar.llm.harness.sandbox.LocalSandboxExecutor;
import org.kendar.llm.harness.session.InMemoryChatSessionStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** E25: idle chats and workspaces are wiped after N days, audited; 0 = off. */
class RetentionSweepTest {

    @TempDir
    Path dir;

    private final List<String> audit = new CopyOnWriteArrayList<>();

    private AgentHarness harness() {
        ModelClient model = new ModelClient() {
            @Override
            public ModelResponse complete(ModelRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                return "";
            }
        };
        return new AgentHarnessBuilder().modelClient(model).sandbox(new LocalSandboxExecutor(new ChatDirLayout(dir)))
                .sessionStore(new InMemoryChatSessionStore()).objectMapper(new ObjectMapper())
                .hook(HookEvent.AUDIT, ctx -> {
                    audit.add(ctx.input().path("action").asText() + " " + ctx.input().path("target").asText());
                    return HookResult.allow();
                }).build();
    }

    private static String chat(AgentHarness h, String owner, String file) throws Exception {
        String id = h.sessions().create("t", owner).chatId();
        Path ws = h.sandbox().workDir(id);
        Files.createDirectories(ws);
        Files.writeString(ws.resolve(file), "x");
        return id;
    }

    @Test
    void offByDefaultTouchesNothing() throws Exception {
        AgentHarness h = harness();
        String id = chat(h, "rita", "a.txt");
        var r = new RetentionSweep(h, java.time.Clock.systemUTC(), 0, 0, org.kendar.llm.cluster.Cluster.memory()).sweep(Instant.now().plus(Duration.ofDays(900)));
        assertTrue(r.chats().isEmpty() && r.workspaces().isEmpty());
        assertTrue(h.sessions().find(id).isPresent());
        assertTrue(Files.exists(h.sandbox().workDir(id).resolve("a.txt")));
    }

    @Test
    void anIdleChatIsDeletedWithItsWorkspaceAndAudited() throws Exception {
        AgentHarness h = harness();
        String id = chat(h, "rita", "a.txt");
        var sweep = new RetentionSweep(h, java.time.Clock.systemUTC(), 30, 0, org.kendar.llm.cluster.Cluster.memory());
        assertTrue(sweep.sweep(Instant.now().plus(Duration.ofDays(29))).chats().isEmpty(), "not yet idle");
        assertEquals(List.of(id), sweep.sweep(Instant.now().plus(Duration.ofDays(31))).chats());
        assertTrue(h.sessions().find(id).isEmpty());
        assertFalse(Files.exists(h.sandbox().workDir(id).resolve("a.txt")));
        assertTrue(audit.contains("retention.chat.delete " + id), audit.toString());
    }

    @Test
    void onASharedClusterOneNodeSweepsPerDay() throws Exception {
        AgentHarness h = harness();
        var backend = new org.kendar.llm.cluster.SharedTestBackend();
        var later = java.time.Clock.fixed(Instant.now().plus(Duration.ofDays(31)), java.time.ZoneOffset.UTC);
        var onA = new RetentionSweep(h, later, 30, 0, backend.node("a"));
        var onB = new RetentionSweep(h, later, 30, 0, backend.node("b"));
        String first = chat(h, "rita", "a.txt");

        onA.sweepQuietly();
        assertTrue(h.sessions().find(first).isEmpty(), "node a swept");
        String second = chat(h, "rita", "b.txt");
        onB.sweepQuietly();
        assertTrue(h.sessions().find(second).isPresent(), "node b skips the day node a swept");

        backend.moving().advance(Duration.ofDays(1));
        onB.sweepQuietly();
        assertTrue(h.sessions().find(second).isEmpty(), "the next day node b may sweep");
    }

    @Test
    void anIdleWorkspaceIsWipedButTheChatStays() throws Exception {
        AgentHarness h = harness();
        String id = chat(h, "rita", "a.txt");
        var sweep = new RetentionSweep(h, java.time.Clock.systemUTC(), 0, 7, org.kendar.llm.cluster.Cluster.memory());
        assertTrue(sweep.sweep(Instant.now().plus(Duration.ofDays(6))).workspaces().isEmpty());
        assertEquals(List.of(id), sweep.sweep(Instant.now().plus(Duration.ofDays(8))).workspaces());
        assertTrue(h.sessions().find(id).isPresent(), "the chat is kept");
        assertFalse(Files.exists(h.sandbox().workDir(id).resolve("a.txt")));
        assertTrue(audit.contains("retention.workspace.wipe " + id), audit.toString());
        // nothing left to wipe the next day
        assertTrue(sweep.sweep(Instant.now().plus(Duration.ofDays(9))).workspaces().isEmpty());
    }

    @Test
    void aRecentlyChangedFileKeepsTheWorkspaceAndNegativeValuesAreRefused() throws Exception {
        AgentHarness h = harness();
        String id = chat(h, "rita", "a.txt");
        Files.setLastModifiedTime(h.sandbox().workDir(id).resolve("a.txt"),
                java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofDays(20))));
        var sweep = new RetentionSweep(h, java.time.Clock.systemUTC(), 0, 7, org.kendar.llm.cluster.Cluster.memory());
        // the chat itself was just updated: the workspace counts as used
        assertTrue(sweep.sweep(Instant.now().plus(Duration.ofDays(1))).workspaces().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new RetentionSweep(h, java.time.Clock.systemUTC(), -1, 0, org.kendar.llm.cluster.Cluster.memory()));
    }
}
