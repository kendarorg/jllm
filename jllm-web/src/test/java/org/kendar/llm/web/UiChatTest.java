package org.kendar.llm.web;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** The messages of a chat and the composer, fed by the events of the server. */
class UiChatTest {

    private static final String CHAT = "/api/chat/c1";

    private final UiStub server = new UiStub()
            .answer("GET", "/api/chat", 200, "[{\"chatId\":\"c1\",\"title\":\"One\"}]")
            .answer("GET", CHAT + "/references", 200, "[]")
            .answer("GET", CHAT + "/approvals", 200, "[]")
            .answer("GET", CHAT + "/usage", 200, "{}")
            .answer("GET", "/api/me/usage", 200, "{}")
            .answer("POST", CHAT + "/messages", 200, "{}")
            .answer("POST", CHAT + "/steer", 200, "{}");
    private UiPage page;

    private void open(String component, String messages) {
        server.answer("GET", CHAT, 200, "{\"chatId\":\"c1\",\"mode\":\"DEFAULT\",\"running\":false,\"lastSeq\":0,\"messages\":" + messages + "}");
        page = UiPage.component(server, component, "{}");
        page.call("store.js", "m => m.openChat('c1')");
    }

    @AfterEach
    void close() {
        page.close();
    }

    // ---- messages

    @Test
    void theHistoryIsShownWithItsToolCalls() {
        open("MessageStream", """
                [{"role":"user","content":"hi **you**"},
                 {"role":"assistant","content":[{"type":"text","text":"**done**"},{"type":"tool_use","id":"t1","name":"grep","input":{"q":"x"}}]},
                 {"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"boom","is_error":true}]}]""");
        assertEquals("hi **you**", page.text(".msg.user"), "what the user wrote is not rendered");
        assertEquals("<p><strong>done</strong></p>", page.html(".msg.assistant .md-body"));
        assertTrue(page.text(".toolgroup").contains("Tool calls (1)"), page.text(".toolgroup"));
        assertTrue(page.text(".toolgroup").contains("1 failed"));
        assertEquals(0, page.count(".tout"), "closed");
        page.clickAt(".toolgroup > summary");
        page.clickAt(".tool > summary");
        assertEquals("boom", page.text(".tout"));
    }

    @Test
    void aStreamedAnswerGrowsAndIsReplacedByTheFinalText() {
        open("MessageStream", "[]");
        server.transientEvent("text_delta", "{\"block\":0,\"text\":\"Hel\"}");
        server.transientEvent("text_delta", "{\"block\":0,\"text\":\"lo **w\"}");
        assertEquals("Hello **w", page.text(".msg.streaming .md-body"));
        server.event("text", "{\"text\":\"Hello **world**\"}");
        assertEquals(0, page.count(".msg.streaming"));
        assertEquals("Hello world", page.text(".msg.assistant .md-body"));
    }

    @Test
    void anAnswerCutByACancelIsMarked() {
        open("MessageStream", "[]");
        server.transientEvent("text_delta", "{\"block\":0,\"text\":\"Hel\"}");
        server.event("cancelled", "{}");
        assertEquals("Hel …", page.text(".msg.partial .md-body"));
        assertEquals("Cancelled.", page.text(".msg.notice"));
    }

    @Test
    void anEventSentTwiceIsShownOnce() {
        open("MessageStream", "[]");
        server.event("text", "{\"text\":\"a\"}");
        page.call("store.js", "m => { m.store.lastSeq = 5; }");
        server.event("text", "{\"text\":\"seen before\"}");
        assertEquals("a", page.text(".md-body"));
    }

    @Test
    void markupOfTheModelIsText() {
        open("MessageStream", "[]");
        server.event("text", "{\"text\":\"<img src=x onerror=alert(1)>\"}");
        assertEquals(0, page.count(".stream img"));
        assertEquals("<img src=x onerror=alert(1)>", page.text(".md-body"));
    }

    @Test
    void theMessageMenuCopiesAndTogglesTheMarkdown() {
        open("MessageStream", "[{\"role\":\"assistant\",\"content\":\"**a**\"}]");
        page.contextMenu(".msg.assistant");
        assertEquals("Show as plain text", page.focused());
        page.press("ArrowDown");
        assertEquals("Copy as markdown", page.focused());
        page.press("Enter");
        assertEquals("[\"**a**\"]", page.outside("clipboard"));
        assertEquals(0, page.count(".ctx-menu"));
        page.click("Show as plain text");
        assertEquals(0, page.count(".md-body"));
        assertTrue(page.text(".msg.assistant").startsWith("**a**"));
    }

    @Test
    void aLostStreamIsOpenedAgainFromTheLastEvent() {
        open("MessageStream", "[]");
        server.event("text", "{\"text\":\"a\"}");
        page.settle();
        server.lose();
        page.settle();
        assertNull(server.streamPath());
        page.advance(2_000);
        assertEquals(CHAT + "/events?after=1", server.streamPath());
    }

    // ---- composer

    @Test
    void enterSendsTheMessage() {
        open("ChatComposer", "[]");
        assertEquals("Message", page.focused());
        page.type("textarea", " hello ");
        page.press("Enter");
        assertEquals("[{\"text\":\"hello\"}]", server.sent("POST", CHAT + "/messages").toString());
        assertEquals("", page.value("textarea"));
    }

    @Test
    void aRefusedMessageComesBackToTheComposer() {
        server.answer("POST", CHAT + "/messages", 429, "{\"error\":\"Too many\"}");
        open("ChatComposer", "[]");
        page.type("textarea", "hello");
        page.click("Send");
        assertEquals("hello", page.value("textarea"));
        assertEquals("Too many", page.call("store.js", "m => m.store.toast.text").asString());
        assertEquals(0, page.call("store.js", "m => m.store.items.length").asInt());
    }

    @Test
    void duringARunAMessageSteersTheChosenAgent() {
        open("ChatComposer", "[]");
        server.event("run_started", "{\"text\":\"go\"}");
        page.type("textarea", "faster");
        page.click("Send");
        server.event("subagent_started", "{\"agentId\":\"s1\",\"agent\":\"x\"}");
        page.select("select", "s1");
        page.type("textarea", "you too");
        page.click("Send");
        assertEquals("[{\"text\":\"faster\"},{\"text\":\"you too\",\"agentId\":\"s1\"}]", server.sent("POST", CHAT + "/steer").toString());
        assertEquals(0, server.sent("POST", CHAT + "/messages").size());
    }

    @Test
    void commandsAndFilesAreSuggested() {
        server.answer("GET", CHAT + "/files?q=re", 200, "[\"docs/readme.md\"]");
        open("ChatComposer", "[]");
        page.call("store.js", "m => { m.store.commands = [{name: '/help', description: 'h', action: 'x'}, {name: '/clear', description: 'c', action: 'x'}]; }");
        page.type("textarea", "/");
        page.press("ArrowDown");
        page.press("Tab");
        assertEquals("/clear ", page.value("textarea"));

        page.type("textarea", "see @re");
        assertEquals(0, page.count(".popup [role=option]"), "asked after a pause in the typing");
        page.advance(150);
        page.press("Enter");
        assertEquals("see @docs/readme.md ", page.value("textarea"));
        assertEquals(0, server.sent("POST", CHAT + "/messages").size());
    }
}
