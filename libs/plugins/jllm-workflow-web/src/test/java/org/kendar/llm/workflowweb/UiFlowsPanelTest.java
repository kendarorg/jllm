package org.kendar.llm.workflowweb;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** The flow designer, with canned answers of the workflow plugin (shapes as documented in {@code WorkflowApi}). */
class UiFlowsPanelTest {

    private static final String BASE = "/api/plugins/jllm-workflow-web";
    private static final String MINE_IN_LIST = ".fl-items li:nth-child(1) button";
    private static final String MINE = """
            {"name":"mine","scope":"personal","start":"write","tasks":{"draft":{"agent":"x","prompt":"About {{input.topic}}"}},
             "steps":{"write":{"type":"task","task":"draft","next":"end"},"end":{"type":"finish"}}}""";

    private final UiStub server = new UiStub()
            .answer("GET", BASE + "/flows", 200, """
                    [{"scope":"personal","name":"mine","roles":[],"canEdit":true,"sharedWithYou":true},
                     {"scope":"global","name":"team","roles":["dev"],"canEdit":false,"sharedWithYou":true}]""")
            .answer("GET", BASE + "/catalog", 200, "{\"actions\":[{\"name\":\"mail\",\"asks\":false,\"roles\":[]}],\"choosers\":[],\"canManageGlobal\":false}")
            .answer("GET", BASE + "/runs", 200, "[]")
            .answer("GET", BASE + "/flows/personal/mine", 200, MINE)
            .answer("GET", BASE + "/flows/global/team", 200, MINE.replace("mine", "team").replace("personal", "global"))
            .answer("POST", BASE + "/flows/validate", 200, "{\"errors\":[]}")
            .answer("PUT", BASE + "/flows/personal", 200, "{}");
    private final UiPage page = UiPage.screen(server, new WorkflowWebPlugin(), "flows", "{me: {id: 'rita', role: 'dev'}}");

    @AfterEach
    void close() {
        page.close();
    }

    private String toast() {
        return page.call("store.js", "m => m.store.toast.text").asString();
    }

    private static String step(String id) {
        return ".fn[data-id=" + id + "]";
    }

    @Test
    void aFlowIsOpenedChangedAndSaved() {
        page.clickAt(MINE_IN_LIST);
        assertEquals("mine", page.text(".fl-title"));
        assertEquals(2, page.count(".fc-svg .fn"));
        assertEquals("write", page.value("#sf-id"), "the start step is selected");
        assertTrue(page.disabled("Save"), "nothing changed");

        page.click("+ Action");
        assertEquals("action", page.value("#sf-id"));
        assertEquals(1, page.count(".fn.error"), "no action chosen yet");
        page.select("#sf-action", "mail");
        assertEquals(0, page.count(".fn.error"));
        page.type("#sf-id", "notify");
        page.clickAt(step("write"));
        assertEquals("notify", page.value("select[aria-label='Next step']"));

        server.answer("GET", BASE + "/flows/personal/mine", 200, MINE.replace("\"next\":\"end\"", "\"next\":\"notify\"")
                .replace("\"end\":{", "\"notify\":{\"type\":\"action\",\"action\":\"mail\",\"next\":\"end\"},\"end\":{"));
        page.click("Save");
        JsonNode flow = server.sent("PUT", BASE + "/flows/personal").get(0);
        assertEquals("notify", flow.at("/steps/write/next").asText());
        assertEquals("{\"type\":\"action\",\"action\":\"mail\",\"next\":\"end\"}", flow.at("/steps/notify").toString());
        assertEquals(flow, server.sent("POST", BASE + "/flows/validate").get(0).path("flow"), "checked before it is saved");
        assertEquals("Saved", toast());
        assertEquals(3, page.count(".fc-svg .fn"));
        assertEquals(0, page.count(".fl-dirty"));
    }

    @Test
    void aNewFlowIsBuiltAndSaved() {
        page.click("New flow");
        page.type("#fs-name", "hello");
        page.click("Tasks");
        page.answerPrompt("greet");
        page.click("+ New task");
        page.type("#tf-agent", "x");
        page.type("#tf-prompt", "Greet {{input.who}}");
        page.click("Main flow");
        page.click("+ Task");
        page.select("#sf-task", "greet");
        page.select("select[aria-label='Next step']", "end");
        page.click("Set as start");
        assertEquals("", page.text(".sf-problems"));

        server.answer("GET", BASE + "/flows/personal/hello", 200, MINE.replace("mine", "hello"));
        page.click("Save");
        assertEquals("Saved", toast());
        JsonNode flow = server.sent("PUT", BASE + "/flows/personal").get(0);
        assertEquals("hello", flow.path("name").asText());
        assertEquals("task", flow.path("start").asText());
        assertEquals("{\"type\":\"task\",\"task\":\"greet\",\"next\":\"end\"}", flow.at("/steps/task").toString());
        assertEquals("Greet {{input.who}}", flow.at("/tasks/greet/prompt").asText());
        assertEquals("hello", page.text(".fl-title"));
    }

    @Test
    void whatTheServerRefusesIsShownOnTheStepAndNotSaved() {
        server.answer("POST", BASE + "/flows/validate", 200, "{\"errors\":[\"step 'write': no such agent\"]}");
        page.clickAt(MINE_IN_LIST);
        page.clickAt(step("end"));
        page.click("+ Finish");
        page.click("Save");
        assertEquals("Not saved: 1 problem(s)", toast());
        assertEquals(1, page.count(step("write") + ".error"));
        page.clickAt(step("write"));
        assertEquals("no such agent", page.text(".sf-problems"));
        assertEquals(0, server.sent("PUT", BASE + "/flows/personal").size());
    }

    @Test
    void aFlowIsStartedWithItsInputs() {
        server.answer("GET", BASE + "/flows/personal/mine/inputs", 200, "[\"topic\"]")
                .answer("POST", BASE + "/runs", 200, "{\"runId\":\"r1\",\"flow\":\"mine\",\"status\":\"RUNNING\"}");
        page.clickAt(MINE_IN_LIST);
        page.click("Start");
        page.type("#fl-in-topic", "cats");
        page.clickAt(".fl-start [type=submit]");
        assertEquals("[{\"name\":\"mine\",\"scope\":\"personal\",\"input\":{\"topic\":\"cats\"}}]", server.sent("POST", BASE + "/runs").toString());
        assertEquals("[\"jllm-workflow-web/runs\",\"r1\"]", page.json("pluginMenu.js", "m => [m.view.value, m.opened.param]").toString(),
                "the run is opened in the Runs screen");
        assertEquals("Started mine (r1): RUNNING", toast());
        assertEquals(0, page.count(".fl-start"));
    }

    @Test
    void aRunIsShownOnTheGraph() {
        server.answer("GET", BASE + "/runs", 200, "[{\"runId\":\"r1\",\"flow\":\"mine\",\"status\":\"WAITING\"},{\"runId\":\"r2\",\"flow\":\"other\",\"status\":\"FAILED\"}]")
                .answer("GET", BASE + "/runs/r1", 200, "{\"runId\":\"r1\",\"flow\":\"mine\",\"status\":\"WAITING\"}")
                .answer("GET", BASE + "/runs/r1/history", 200, "[{\"step\":\"write\"},{\"step\":\"end\"}]");
        page.clickAt(MINE_IN_LIST);
        assertEquals(2, page.count("#fl-run option"), "none, and the run of this flow");
        page.select("#fl-run", "r1");
        assertEquals(2, page.count(".fn.visited"));
        assertEquals(1, page.count(step("end") + ".active"));
        assertEquals(1, page.count(".fc-edge.walked"));
    }

    @Test
    void aGlobalFlowIsReadOnlyAndCanBeCopied() {
        server.answer("POST", BASE + "/flows/team/copy", 200, "{\"name\":\"team2\"}")
                .answer("GET", BASE + "/flows/personal/team2", 200, MINE.replace("mine", "team2"));
        page.clickAt(".fl-items li:nth-child(2) button");
        assertTrue(page.disabled("+ Task"));
        assertFalse(page.text(".fl-head").contains("Save"));
        page.answerPrompt("team2");
        page.click("Copy to mine");
        assertEquals("[{\"newName\":\"team2\"}]", server.sent("POST", BASE + "/flows/team/copy").toString());
        assertEquals("team2", page.text(".fl-title"));
    }

    @Test
    void aFlowIsDeletedAfterAConfirmation() {
        server.answer("DELETE", BASE + "/flows/personal/mine", 200, "{}");
        page.clickAt(MINE_IN_LIST);
        page.answerConfirm(false);
        page.click("Delete");
        assertEquals(0, server.sent("DELETE", BASE + "/flows/personal/mine").size());
        page.answerConfirm(true);
        page.click("Delete");
        assertEquals(1, server.sent("DELETE", BASE + "/flows/personal/mine").size());
        assertEquals("Select a flow or create a new one.", page.text(".fl-main"));
    }
}
