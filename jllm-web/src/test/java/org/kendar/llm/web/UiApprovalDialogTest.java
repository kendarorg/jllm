package org.kendar.llm.web;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** The approval dialog: what the user reads, and the answer each button sends. */
class UiApprovalDialogTest {

    private static final String ANSWERS = "/api/chat/c1/approvals/a1";

    private final UiStub server = new UiStub().answer("POST", ANSWERS, 200, "{}");
    private final UiPage page = UiPage.component(server, "ApprovalDialog", "{}");

    @AfterEach
    void close() {
        page.close();
    }

    private void ask(String approval) {
        page.call("store.js", "m => { m.store.chatId = 'c1'; m.store.approvals.push(" + approval + "); }");
    }

    @Test
    void approveSendsTheAnswerAndClosesTheDialog() {
        assertEquals(0, page.count(".dialog"));
        ask("{id: 'a1', type: 'tool', title: 'Run a command', preview: '+ new\\n- old\\nsame'}");
        assertEquals("Run a command", page.text("#dlg-title"));
        assertEquals("+ new", page.text(".diff .add"));
        assertEquals("- old", page.text(".diff .del"));
        assertEquals("Approve", page.focused());

        page.click("Approve");
        assertEquals("[{\"approved\":true,\"editedText\":null,\"remember\":false,\"rememberDir\":false}]", server.sent("POST", ANSWERS).toString());
        assertEquals(0, page.count(".dialog"));
    }

    private String answer() {
        assertEquals(1, server.sent("POST", ANSWERS).size(), "one answer");
        return server.sent("POST", ANSWERS).get(0).toString();
    }

    @Test
    void rejectAndEscapeBothRefuse() {
        ask("{id: 'a1', type: 'tool', title: 't', preview: 'p'}");
        page.click("Reject");
        assertTrue(answer().startsWith("{\"approved\":false,\"editedText\":null"), answer());

        ask("{id: 'a1', type: 'tool', title: 't', preview: 'p'}");
        page.press("Escape");
        assertFalse(server.sent("POST", ANSWERS).get(1).path("approved").asBoolean(true));
        assertEquals(0, page.count(".dialog"));
    }

    @Test
    void enterOnTheOpenedDialogApproves() {
        ask("{id: 'a1', type: 'tool', title: 't', preview: 'p'}");
        page.press("Enter");
        assertTrue(answer().startsWith("{\"approved\":true"), answer());
    }

    @Test
    void hiddenAndReorderingCharactersAreNotShown() {
        ask("{id: 'a1', type: 'tool', title: 'Run\\u202E it', preview: 'rm \\u200B-rf\\u2066 x'}");
        assertEquals("Run it", page.text("#dlg-title"));
        assertEquals("rm -rf x", page.text(".diff"));
    }

    @Test
    void markupInThePreviewIsText() {
        ask("{id: 'a1', type: 'tool', title: '<b>t</b>', preview: '<img src=x onerror=alert(1)>'}");
        assertEquals(0, page.count(".dialog img, .dialog b"));
        assertEquals("<img src=x onerror=alert(1)>", page.text(".diff"));
    }

    @Test
    void aToolCanBeAllowedForTheChat() {
        ask("{id: 'a1', type: 'tool', title: 't', preview: 'p'}");
        page.click("Allow for this chat");
        assertTrue(answer().contains("\"remember\":true"), answer());
    }

    @Test
    void anEditedContextIsSent() {
        ask("{id: 'a1', type: 'context', title: 't', preview: 'old', proposed: 'new'}");
        assertEquals("new", page.value("textarea"));
        page.type("textarea", "better");
        page.click("Approve");
        assertTrue(answer().contains("\"editedText\":\"better\""), answer());
    }

    @Test
    void theOfferedFolderIsAllowed() {
        ask("{id: 'a1', type: 'write', title: 't', preview: 'p', writeDir: 'src'}");
        page.click("Allow writes in src/ and subfolders");
        assertEquals("{\"approved\":true,\"editedText\":null,\"remember\":false,\"rememberDir\":true}", answer());
    }

    @Test
    void aTypedFolderOutsideTheProjectIsRefusedInThePage() {
        ask("{id: 'a1', type: 'write', title: 't', preview: 'p', writeDir: 'src'}");
        for (String dir : new String[]{"/etc", "C:/x", "a/../../b", "a\\\\..\\\\b", "x/.GIT/hooks"}) {
            page.type(".dialog input", dir);
            page.clickAt(".dialog-foot button:nth-of-type(2)");
            assertTrue(page.text(".dialog-error").contains("Path not allowed"), dir);
        }
        assertEquals(0, server.sent("POST", ANSWERS).size());
        page.type(".dialog input", "docs");
        assertEquals(0, page.count(".dialog-error"), "a new choice clears the error");
        page.click("Allow writes in docs/");
        assertEquals("{\"approved\":true,\"editedText\":\"docs\",\"remember\":false,\"rememberDir\":true}", answer());
    }

    @Test
    void anAnswerTheServerRefusesKeepsTheDialogOpen() {
        server.answer("POST", ANSWERS, 400, "{\"error\":\"No such folder\"}");
        ask("{id: 'a1', type: 'tool', title: 't', preview: 'p'}");
        page.click("Approve");
        assertEquals("No such folder", page.text(".dialog-error"));
        assertEquals(1, page.count(".dialog"));
    }

    @Test
    void theNextApprovalFollows() {
        ask("{id: 'a1', type: 'tool', title: 'first', preview: 'p'}");
        ask("{id: 'a2', type: 'host', title: 'second', preview: 'p', host: 'a.test'}");
        assertEquals("first", page.text("#dlg-title"));
        page.click("Approve");
        assertEquals("second", page.text("#dlg-title"));
        assertEquals("Allow once", page.focused());
        assertEquals(1, page.count(".btn-primary"));
    }
}
