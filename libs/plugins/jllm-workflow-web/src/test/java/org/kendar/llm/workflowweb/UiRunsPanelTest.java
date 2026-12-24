package org.kendar.llm.workflowweb;

import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** The runs of the user, with canned answers of the endpoints, and what the plugin shows while its screens are closed. */
class UiRunsPanelTest {

    private static final String BASE = "/api/plugins/jllm-workflow-web";
    private static final String WAITING = """
            {"runId":"run-1-abcdef","flow":"refund","status":"waiting","startedAt":1000,"pending":{"key":"q1","kind":"SINGLE",
             "title":"Pay it back?","who":"rita","required":true,"facts":{"amount":12},
             "options":[{"value":"yes","label":"Yes"},{"value":"no","label":"No"}]}}""";
    private static final String DONE = """
            {"runId":"run-1-abcdef","flow":"refund","status":"completed","startedAt":1000,"endedAt":66000,"result":{"paid":true}}""";
    private static final String BROKEN = """
            {"runId":"run-2-abcdef","flow":"report","status":"failed","startedAt":1000,"endedAt":2000,"error":{"message":"no model"}}""";

    private final UiStub server = new UiStub();

    private void runs(String first, String waiting) {
        server.answer("GET", BASE + "/runs", 200, "[" + first + "," + BROKEN + "]")
                .answer("GET", BASE + "/runs/run-1-abcdef", 200, first)
                .answer("GET", BASE + "/runs/run-1-abcdef/history", 200, "[{\"step\":\"check\",\"kind\":\"done\",\"detail\":\"ok\"}]")
                .answer("GET", BASE + "/waiting", 200, waiting);
    }

    private UiPage screen(String param) {
        return UiPage.screen(server, new WorkflowWebPlugin(), "runs", "{me: {id: 'rita', role: 'dev'}, param: " + param + "}");
    }

    @Test
    void aWaitingRunIsAnswered() {
        runs(WAITING, "[" + WAITING + "]");
        try (UiPage page = screen("null")) {
            assertEquals(0, page.count(".wf-run"));
            assertTrue(page.text(".wf-table").contains("no model"), page.text(".wf-table"));
            page.click("refund");
            assertEquals("Pay it back?", page.text(".wf-question h4"));
            assertTrue(page.text(".wf-facts").contains("amount 12"), page.text(".wf-facts"));
            assertTrue(page.disabled("Answer"), "nothing chosen");
            page.clickAt(".wf-option:nth-of-type(2) input");
            server.answer("POST", BASE + "/runs/run-1-abcdef/answer", 200, DONE);
            runs(DONE, "[]");
            page.click("Answer");
            assertEquals("[{\"answer\":\"no\"}]", server.sent("POST", BASE + "/runs/run-1-abcdef/answer").toString());
            assertEquals(0, page.count(".wf-question"));
            assertTrue(page.text(".wf-run").contains("Result {\"paid\":true}"), page.text(".wf-run"));
            assertTrue(page.text(".wf-times").contains("took 1m 5s"), page.text(".wf-times"));
        }
    }

    @Test
    void theRunItIsOpenedWithIsShownAndCancelled() {
        runs(WAITING, "[" + WAITING + "]");
        try (UiPage page = screen("'run-1-abcdef'")) {
            assertEquals("check done ok", page.text(".wf-history li"));
            server.answer("POST", BASE + "/runs/run-1-abcdef/cancel", 200, "{}");
            runs(WAITING.replace("waiting", "cancelled"), "[]");
            page.click("Cancel run");
            assertEquals(1, server.sent("POST", BASE + "/runs/run-1-abcdef/cancel").size());
            assertEquals("cancelled", page.text(".wf-run .wf-status"));
            assertFalse(page.text(".wf-run").contains("Cancel run"));
        }
    }

    /** The whole web UI, signed in as {@code rita}. */
    private UiPage application() {
        server.answer("GET", "/api/me", 200, "{\"id\":\"rita\",\"name\":\"Rita\",\"role\":\"dev\"}")
                .answer("GET", "/api/chat", 200, "[]").answer("POST", "/api/chat", 200, "{\"chatId\":\"c1\",\"title\":\"\"}")
                .answer("GET", "/api/chat/c1", 200, "{\"chatId\":\"c1\",\"title\":\"\",\"mode\":\"default\",\"running\":false,\"messages\":[],\"pendingApprovals\":[],\"lastSeq\":0}")
                .plugin(new WorkflowWebPlugin());
        return UiPage.application(server);
    }

    @Test
    void theMenuShowsTheQuestionsThatWaitAndFollowsThem() {
        runs(WAITING, "[" + WAITING + "]");
        try (UiPage page = application()) {
            assertTrue(page.text("header").contains("Settings Skills Flows Tasks Runs1 Sign out"), page.text("header"));
            assertEquals(1, page.count(".menu-badge[aria-label='1 waiting']"));
            page.click("+ New chat");
            assertEquals("1 workflow question waiting for you Open", page.text(".menu-notice"));
            page.click("Open");
            assertEquals(2, page.count(".wf-table .btn-link"));

            runs(DONE, "[]");
            server.push("jllm-workflow-web", "waiting", "{\"count\":0}");
            server.push("jllm-workflow-web", "run", "{\"runId\":\"run-1-abcdef\",\"status\":\"completed\"}");
            assertEquals("completed failed", page.text(".wf-status").replace('\n', ' '), "the open screen follows its runs");
            assertEquals(0, page.count(".menu-badge"));
            page.click("Chats");
            assertEquals(0, page.count(".menu-notice"));
        }
    }

    @Test
    void aScreenClosedWhileItLoadsStopsAskingForTheRuns() {
        runs(WAITING, "[]");
        try (UiPage page = application()) {
            Runnable answer = server.hold("GET", BASE + "/runs");
            page.click("Runs");
            assertEquals(1, server.sent("GET", BASE + "/runs").size());
            page.click("Chats");
            answer.run();
            assertTrue(page.count(".chat-layout") == 1 && page.count(".wf") == 0);
            server.push("jllm-workflow-web", "run", "{\"runId\":\"run-1-abcdef\",\"status\":\"completed\"}");
            page.settle();
            assertEquals(1, server.sent("GET", BASE + "/runs").size());
        }
    }

    @Test
    void aStartedFlowIsFollowedInTheRunsScreen() {
        runs(WAITING, "[]");
        server.answer("GET", BASE + "/flows", 200, "[{\"scope\":\"personal\",\"name\":\"refund\",\"roles\":[],\"canEdit\":true}]")
                .answer("GET", BASE + "/catalog", 200, "{\"actions\":[],\"choosers\":[],\"canManageGlobal\":false}")
                .answer("GET", BASE + "/flows/personal/refund", 200, "{\"name\":\"refund\",\"scope\":\"personal\",\"start\":\"end\",\"tasks\":{},\"steps\":{\"end\":{\"type\":\"finish\"}}}")
                .answer("GET", BASE + "/flows/personal/refund/inputs", 200, "[]")
                .answer("POST", BASE + "/runs", 200, WAITING);
        try (UiPage page = application()) {
            page.click("Flows");
            page.clickAt(".fl-items li button");
            page.click("Start");
            page.clickAt(".fl-start [type=submit]");
            assertEquals("refund waiting", page.text(".wf-run > h4"));
            assertTrue(page.text("#toast").contains("Started refund (run-1-ab): waiting"), page.text("#toast"));
            page.click("Runs");
            page.click("Runs");
            assertEquals(0, page.count(".wf-run"), "the menu opens the list");
        }
    }

    @Test
    void noItemIsShownWhileTheEngineIsOff() {
        try (UiPage page = application()) { // /waiting answers 404
            assertTrue(page.text("header").contains("Settings Skills Sign out"), page.text("header"));
        }
    }
}
