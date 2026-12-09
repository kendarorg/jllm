package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.Identity;
import org.kendar.llm.harness.auth.RunLimits;
import org.kendar.llm.harness.auth.UserLimits;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.settings.GlobalLimits;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The run limits: the user's override over the live global value, for sub-agents and the turn extension. */
class UserRunLimitsTest {

    @TempDir
    Path base;

    private static final RunLimits GLOBAL = RunLimits.of(Duration.ofSeconds(30), Duration.ofSeconds(60),
            new HarnessConfig.TurnExtension(true, 3, 20));

    /** The user of each chat, set by the test. */
    private final Map<String, String> chatUser = new ConcurrentHashMap<>();

    /** {@code limits} gives each user's override. */
    private Identity identity(Map<String, UserLimits> limits) {
        return new Identity(null,
                p -> new UserPolicy(null, null, null, null, null, null, UserPolicy.Scoped.ON, null, false, false,
                        false, limits.get(p.id())),
                id -> new HarnessPrincipal(id, Set.of("r"), Map.of()),
                chatUser::get);
    }

    private static UserLimits timeout(int seconds) {
        return new UserLimits(seconds, null, null, null, null, null);
    }

    @Test
    void resolutionOrderIsUserOverrideThenGlobal() {
        RunLimits r = new UserLimits(5, null, false, null, 7, null).over(GLOBAL);
        assertEquals(Duration.ofSeconds(5), r.subAgentTimeout());
        assertEquals(Duration.ofSeconds(60), r.subAgentBatchTimeout(), "unset field: the global value");
        assertFalse(r.turnExtensionEnabled(), "an explicit false beats a global true");
        assertEquals(3, r.maxExtensions());
        assertEquals(7, r.maxTurnsPerExtension());
        assertEquals(GLOBAL, UserLimits.NONE.over(GLOBAL));
        assertTrue(UserLimits.NONE.isEmpty());
    }

    @Test
    void userLimitsAreValidatedWithTheGlobalRanges() {
        assertDoesNotThrow(() -> new UserLimits(1, 86_400, true, 1, 1, null));
        assertDoesNotThrow(() -> new UserLimits(null, null, null, 100, 1000, null));
        for (int bad : new int[]{0, -1, 86_401}) {
            assertThrows(IllegalArgumentException.class, () -> new UserLimits(bad, null, null, null, null, null));
            assertThrows(IllegalArgumentException.class, () -> new UserLimits(null, bad, null, null, null, null));
        }
        assertThrows(IllegalArgumentException.class, () -> new UserLimits(null, null, null, 101, null, null));
        assertThrows(IllegalArgumentException.class, () -> new UserLimits(null, null, null, 0, null, null));
        assertThrows(IllegalArgumentException.class, () -> new UserLimits(null, null, null, null, 1001, null));
        assertThrows(IllegalArgumentException.class, () -> new UserLimits(null, null, null, null, 0, null));
    }

    @Test
    void jsonRoundTripKeepsOnlyTheSetKeys() throws Exception {
        UserLimits l = new UserLimits(10, null, true, null, 40, null);
        JsonNode j = l.toJson();
        assertEquals(3, j.size());
        assertEquals(l, UserLimits.fromJson(j));
        assertEquals(UserLimits.NONE, UserLimits.fromJson(MAPPER.readTree("{}")));
        assertThrows(IllegalArgumentException.class, () -> UserLimits.fromJson(MAPPER.readTree("{\"bogus\":1}")));
        assertThrows(IllegalArgumentException.class,
                () -> UserLimits.fromJson(MAPPER.readTree("{\"maxExtensions\":\"3\"}")));
        assertThrows(IllegalArgumentException.class,
                () -> UserLimits.fromJson(MAPPER.readTree("{\"subAgentTimeoutSeconds\":999999}")));
    }

    @Test
    void globalLimitsOfADocumentDefaultAndIgnoreInvalidValues() throws Exception {
        RunLimits d = GlobalLimits.of(MAPPER.readTree("{}"));
        assertEquals(Duration.ofSeconds(900), d.subAgentTimeout());
        assertEquals(Duration.ofSeconds(1800), d.subAgentBatchTimeout());
        assertFalse(d.turnExtensionEnabled());
        assertEquals(RunLimits.defaults(), d);
        RunLimits s = GlobalLimits.of(MAPPER.readTree("{\"execution\":{\"subAgentTimeoutSeconds\":12,"
                + "\"subAgentBatchTimeoutSeconds\":0},\"loop\":{\"turnExtension\":{\"enabled\":true,\"maxExtensions\":9}}}"));
        assertEquals(Duration.ofSeconds(12), s.subAgentTimeout());
        assertEquals(Duration.ofSeconds(1800), s.subAgentBatchTimeout(), "not positive: the default");
        assertTrue(s.turnExtensionEnabled());
        assertEquals(9, s.maxExtensions());
        assertEquals(20, s.maxTurnsPerExtension());
    }

    private static SubAgentRunner sleeping(long ms) {
        try {
            SubAgentRunner loop = mock(SubAgentRunner.class);
            when(loop.run(any())).thenAnswer(i -> {
                Thread.sleep(ms);
                return "done";
            });
            return loop;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String status(SubAgentTool tool, String chat) throws Exception {
        JsonNode r = MAPPER.readTree(tool.execute(new ToolContext(chat, base), json("{'prompts':['x']}")));
        return r.get(0).get("status").asText();
    }

    @Test
    void subAgentToolUsesTheTimeoutOfTheChatsUser() throws Exception {
        AtomicReference<RunLimits> global = new AtomicReference<>(GLOBAL); // 30 s
        Identity who = identity(Map.of("short", timeout(1)));
        chatUser.put("c-short", "short");
        chatUser.put("c-other", "other");
        SubAgentRunner runner = sleeping(1500);
        SubAgentTool tool = new SubAgentTool(() -> runner, MAPPER, new AgentCatalog(List.of()), true,
                chat -> who.policyOf(chat).limits().over(global.get()));

        assertEquals("timeout", status(tool, "c-short"), "the user's 1 s beats the global 30 s");
        assertEquals("ok", status(tool, "c-other"), "a user without override gets the global value");
    }

    @Test
    void aChangedGlobalLimitAppliesToTheNextRunWithoutRebuilding() throws Exception {
        AtomicReference<JsonNode> document = new AtomicReference<>(MAPPER.readTree(
                "{\"execution\":{\"subAgentTimeoutSeconds\":1}}"));
        Identity who = identity(Map.of());
        chatUser.put("c-a", "a");
        SubAgentRunner runner = sleeping(1500);
        SubAgentTool tool = new SubAgentTool(() -> runner, MAPPER, new AgentCatalog(List.of()), true,
                chat -> who.policyOf(chat).limits().over(GlobalLimits.of(document.get())));

        assertEquals("timeout", status(tool, "c-a"));
        document.set(MAPPER.readTree("{\"execution\":{\"subAgentTimeoutSeconds\":30}}")); // an admin PUT
        assertEquals("ok", status(tool, "c-a"), "the same tool instance reads the new limit");
        document.set(MAPPER.readTree("{\"execution\":{\"subAgentTimeoutSeconds\":1}}"));
        assertEquals("timeout", status(tool, "c-a"));
    }

    private Rig rig(boolean globalEnabled, Identity who) {
        Rig rig = new Rig(base);
        rig.register(tool("ping", "G", ToolKind.READ_ONLY, (c, in) -> "pong"));
        rig.configure(c -> c.withMaxTurns(2).withLoop(new HarnessConfig.Loop(null, null, 10, false, null,
                new HarnessConfig.TurnExtension(globalEnabled, 3, 20))));
        rig.identity(who);
        return rig;
    }

    private String chatOf(Rig rig, String user) {
        String chat = rig.newChat();
        chatUser.put(chat, user);
        return chat;
    }

    @Test
    void turnExtensionIsOfferedPerUser() {
        Identity who = identity(Map.of("yes", new UserLimits(null, null, true, null, null, null),
                "no", new UserLimits(null, null, false, null, null, null)));
        Rig off = rig(false, who);
        off.model.enqueue(text("hi"));
        off.loop.run(chatOf(off, "yes"), "go", new Events(), () -> false, null);
        assertTrue(off.model.requests.get(0).toolNames().contains("request_more_turns"),
                "global off, the user's override on");

        Rig on = rig(true, who);
        on.model.enqueue(text("hi"));
        on.loop.run(chatOf(on, "no"), "go", new Events(), () -> false, null);
        assertFalse(on.model.requests.get(0).toolNames().contains("request_more_turns"),
                "global on, the user's override off");
    }

    @Test
    void turnExtensionCapsAreTheUsers() {
        Identity who = identity(Map.of("cap", new UserLimits(null, null, null, null, 4, null)));
        Rig rig = rig(true, who);
        rig.model.enqueue(toolUse("t1", "request_more_turns", "{\"turns\":1000,\"reason\":\"x\"}"), text("done"));
        Events ev = new Events();

        rig.loop.run(chatOf(rig, "cap"), "go", ev, () -> false, null);

        assertEquals(6, ev.ofType("turns_extended").get(0).path("limit").asInt(), "2 turns + the user's cap of 4");
    }
}
