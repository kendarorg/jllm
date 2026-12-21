package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.HarnessTestSupport.Events;
import org.kendar.llm.harness.HarnessTestSupport.Rig;
import org.kendar.llm.harness.session.ChatToolSet;
import org.kendar.llm.harness.tools.GoogleNativeTools;
import org.kendar.llm.harness.tools.HarnessTool;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.*;

/** What a provider ran on its own side is reported and taints the chat; tools that are off until turned on. */
class ServerToolsAndOptInTest {

    @TempDir
    Path base;

    private static final String SERVER = "[{\"type\":\"server_tool\",\"tool\":\"google_search\",\"input\":\"q\","
            + "\"result\":\"https://example.com/a\"},{\"type\":\"text\",\"text\":\"answer\"}]";

    @Test
    void serverToolBlockBecomesAnEventTaintsTheChatAndNeverEntersTheLog() {
        Rig rig = new Rig(base);
        rig.configure(c -> c.withOutput(new HarnessConfig.Output(30_000, 2_000, "wrap", true, List.of())));
        String chat = rig.newChat();
        rig.model.enqueue(resp("end_turn", SERVER));
        Events events = new Events();

        rig.loop.run(chat, "search", events, () -> false, null);

        List<JsonNode> seen = events.ofType("server_tool");
        assertEquals(1, seen.size());
        assertEquals("google_search", seen.get(0).path("tool").asText());
        assertEquals("https://example.com/a", seen.get(0).path("result").asText());
        assertTrue(rig.loop.taint().isTainted(chat));
        assertFalse(rig.sessions.messages(rig.sessions.get(chat)).toString().contains("server_tool"));
        assertTrue(rig.sessions.messages(rig.sessions.get(chat)).toString().contains("answer"));
    }

    @Test
    void serverToolDoesNotTaintWhenTaintGatingIsOff() {
        Rig rig = new Rig(base);
        rig.configure(c -> c.withOutput(new HarnessConfig.Output(30_000, 2_000, "wrap", false, List.of())));
        String chat = rig.newChat();
        rig.model.enqueue(resp("end_turn", SERVER));
        rig.loop.run(chat, "search", new Events(), () -> false, null);
        assertFalse(rig.loop.taint().isTainted(chat));
    }

    @Test
    void optInToolIsOffUntilTheChatOrTheHarnessTurnsItOn() {
        Rig rig = new Rig(base);
        List<HarnessTool> google = new GoogleNativeTools().tools();
        rig.register(google.toArray(new HarnessTool[0]));
        rig.sessions.optInTools(List.of("google_search", "google_url_context", "google_code_execution"));

        // a chat without a tool set of its own: off for the whole harness until turned on
        String plain = rig.newChat();
        rig.model.enqueue(text("a"), text("b"));
        rig.loop.run(plain, "go", new Events(), () -> false, null);
        assertFalse(rig.model.requests.get(0).toolNames().contains("google_search"));
        rig.sessions.setOptInEnabled("google_search", true);
        rig.loop.run(plain, "again", new Events(), () -> false, null);
        List<String> names = rig.model.requests.get(1).toolNames();
        assertTrue(names.contains("google_search"));
        assertFalse(names.contains("google_url_context"));

        // a chat with its own set: the tool is in the set, off, and that chat turns it on
        String own = rig.newChat();
        ChatToolSet set = ChatToolSet.capture(List.of(), List.of("google_url_context"), null, null, null);
        rig.sessions.setChatToolSet(own, set);
        rig.model.enqueue(text("c"), text("d"));
        rig.loop.run(own, "go", new Events(), () -> false, null);
        assertFalse(rig.model.requests.get(2).toolNames().contains("google_url_context"));
        rig.sessions.setChatToolSet(own, set.with(ChatToolSet.Kind.TOOL, "google_url_context", true));
        rig.loop.run(own, "again", new Events(), () -> false, null);
        assertTrue(rig.model.requests.get(3).toolNames().contains("google_url_context"));
    }

    @Test
    void oldChatSetWithoutTheOptInToolDoesNotOfferIt() {
        Rig rig = new Rig(base);
        rig.register(new GoogleNativeTools().tools().toArray(new HarnessTool[0]));
        rig.sessions.optInTools(List.of("google_search"));
        String chat = rig.newChat();
        rig.sessions.setChatToolSet(chat, ChatToolSet.capture(List.of(), null, null, null, null)); // captured before
        rig.model.enqueue(text("a"));
        rig.loop.run(chat, "go", new Events(), () -> false, null);
        assertFalse(rig.model.requests.get(0).toolNames().contains("google_search"));
        assertFalse(rig.sessions.chatAllowsTool(chat, "google_search"));
    }
}
