package org.kendar.llm.workflowweb;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** The task catalogue, with canned answers of the endpoints. */
class UiTasksPanelTest {

    private static final String BASE = "/api/plugins/jllm-workflow-web";
    private static final String GREET = """
            {"name":"greet","scope":"personal","version":2,"agent":"x","prompt":"Greet {{who}} in {{language}}","answer":"text",
             "vars":{"who":{},"language":{"default":"English"}}}""";
    private static final String LIST = """
            [{"scope":"personal","name":"greet","version":2,"roles":[],"canEdit":true},
             {"scope":"global","name":"sum","version":1,"roles":["dev"],"canEdit":false}]""";

    private final UiStub server = new UiStub()
            .answer("GET", BASE + "/tasks", 200, LIST)
            .answer("GET", BASE + "/catalog", 200, "{\"actions\":[],\"choosers\":[],\"canManageGlobal\":false}")
            .answer("GET", BASE + "/tasks/personal/greet", 200, GREET)
            .answer("GET", BASE + "/tasks/global/sum", 200, GREET.replace("greet", "sum").replace("personal", "global"))
            .answer("GET", BASE + "/tasks/personal/greet/tools", 200, "{\"allowedTools\":null,\"disabledTools\":[],\"canEditAllowed\":false}")
            .answer("GET", BASE + "/tasks/global/sum/tools", 200, "{\"allowedTools\":null,\"disabledTools\":[],\"canEditAllowed\":false}")
            .answer("GET", "/api/me/tools", 200, "{}")
            .answer("POST", BASE + "/tasks/validate", 200, "{\"errors\":[]}")
            .answer("PUT", BASE + "/tasks/personal", 200, "{}");
    private final UiPage page = UiPage.screen(server, new WorkflowWebPlugin(), "tasks", "{me: {id: 'rita', role: 'dev'}}");

    @AfterEach
    void close() {
        page.close();
    }

    private String toast() {
        return page.call("store.js", "m => m.store.toast.text").asString();
    }

    private void open(int n) {
        page.clickAt(".fl-items li:nth-child(" + n + ") button");
    }

    @Test
    void aChangedTaskIsSavedAsTheNextVersion() {
        open(1);
        assertEquals("greet", page.text(".fl-title"));
        assertTrue(page.disabled("Save"), "nothing changed");
        page.type("#tk-prompt", "Greet {{who}} politely in {{language}}");
        page.click("Save");
        JsonNode sent = server.sent("PUT", BASE + "/tasks/personal").get(0);
        assertEquals(3, sent.path("version").asInt());
        assertEquals("Greet {{who}} politely in {{language}}", sent.path("prompt").asText());
        assertEquals(sent, server.sent("POST", BASE + "/tasks/validate").get(0).path("task"), "checked before it is saved");
        assertEquals("Saved version 3", toast());
    }

    @Test
    void aNewTaskNeedsWhatItUses() {
        page.click("New task");
        page.type("#tk-name", "ask");
        page.type("#tk-agent", "x");
        page.type("#tk-prompt", "About {{topic}}");
        page.click("Save");
        assertEquals("Not saved: fix the problems first", toast());
        assertEquals("The text uses {{topic}}, which is not declared as a variable.", page.text(".sf-problems"));
        page.answerPrompt("topic");
        page.click("+ Variable");
        server.answer("GET", BASE + "/tasks/personal/ask", 200, GREET.replace("greet", "ask"));
        page.click("Save");
        JsonNode sent = server.sent("PUT", BASE + "/tasks/personal").get(0);
        assertEquals("ask", sent.path("name").asText());
        assertEquals("{\"topic\":{}}", sent.path("vars").toString());
    }

    @Test
    void aTaskRunsWithItsVariablesAndTheRunIsOpened() {
        server.answer("POST", BASE + "/tasks/greet/run", 200, "{\"runId\":\"r-123456789\",\"status\":\"PENDING\"}");
        open(1);
        page.click("Run");
        assertEquals("English", page.value("#tk-run-language"));
        page.clickAt(".fl-start [type=submit]");
        assertEquals("Give a value for: who", toast());
        page.type("#tk-run-who", "Ann");
        page.clickAt(".fl-start [type=submit]");
        assertEquals("[{\"scope\":\"personal\",\"vars\":{\"who\":\"Ann\",\"language\":\"English\"},\"version\":2}]",
                server.sent("POST", BASE + "/tasks/greet/run").toString());
        assertEquals("Started task greet (r-123456): PENDING", toast());
        assertEquals("[\"jllm-workflow-web/runs\",\"r-123456789\"]",
                page.json("pluginMenu.js", "m => [m.view.value, m.opened.param]").toString());
    }

    @Test
    void aSharedTaskIsReadOnlyAndCanBeRun() {
        open(2);
        assertTrue(page.text(".fl-head").contains("read only"));
        assertFalse(page.text(".fl-head").contains("Save"));
        assertFalse(page.disabled("Run"));
    }
}
