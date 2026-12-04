package org.kendar.llm.harness.agent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessTestSupport.*;
import org.kendar.llm.harness.llm.FakeModelClient;
import org.kendar.llm.harness.tools.ToolKind;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** The fake provider driving the real loop. */
class FakeProviderHarnessTest {

    @TempDir
    Path base;

    Rig rig;
    String chatId;
    FakeModelClient fake;
    AgentLoop loop;
    AtomicInteger executions = new AtomicInteger();

    @BeforeEach
    void setUp() {
        rig = new Rig(base);
        chatId = rig.newChat();
        fake = new FakeModelClient(0, MAPPER);
        loop = rig.loopWith(fake);
        rig.register(tool("bash", "Shell", ToolKind.OTHER, (c, in) -> {
            executions.incrementAndGet();
            return "ran " + in.path("x").asText();
        }));
    }

    private Events answering(boolean approve) {
        Events ev = new Events();
        ev.also = (type, data) -> {
            if ("approval_request".equals(type)) {
                assertTrue(rig.approvals.resolve(chatId, data.get("id").asText(), approve, null, false, false));
            }
        };
        return ev;
    }

    private static String reply(Events ev) {
        var texts = ev.ofType("text");
        return texts.get(texts.size() - 1).get("text").asText();
    }

    private String say(AgentLoop l, String text, boolean approve) {
        Events ev = answering(approve);
        l.run(chatId, text, ev, () -> false, null);
        return reply(ev);
    }

    private String say(String text) {
        return say(loop, text, true);
    }

    @Test
    void echoes() {
        assertEquals("echo hi", say("hi"));
    }

    @Test
    void useWithApprovalRunsTheToolAndPassesTheResultThrough() {
        rig.requiresApproval.put("bash", true);
        assertTrue(say("!use bash").startsWith("x (string)"));
        assertEquals("ran ls", say("ls"));
        assertEquals(1, executions.get());
        assertEquals("echo next", say("next"));
    }

    @Test
    void useDeniedPassesTheDenialThrough() {
        rig.requiresApproval.put("bash", true);
        say("!use bash");
        assertEquals(AgentLoop.REJECTED, say(loop, "rm", false));
        assertEquals(0, executions.get());
    }

    @Test
    void subAgentSharesTheCannedQueue() {
        // the rig runs sub-agents on its own model: route it to the same fake client
        rig.model.handler = fake::complete;
        say("!cannedlist [{\"toolUses\":[{\"name\":\"task\",\"input\":{\"prompts\":[\"p\"]}}]},"
                + "\"sub answer\", \"main final\"]");
        // the first entry was the reply to the command: the task ran, the sub-agent took the second entry and the
        // main agent the third
        var last = rig.sessions.messages(rig.sessions.get(chatId));
        assertTrue(last.toString().contains("sub answer"), last.toString());
        assertTrue(last.toString().contains("main final"), last.toString());
        assertEquals("echo after", say("after"), last.toString());
    }

    @Test
    void stateSurvivesAResume() {
        say("!cannedlist [\"a\", \"b\", \"c\"]");
        assertEquals("b", say("x"));
        AgentLoop resumed = rig.loopWith(new FakeModelClient(0, MAPPER));
        assertEquals("c", say(resumed, "y", true));
    }
}
