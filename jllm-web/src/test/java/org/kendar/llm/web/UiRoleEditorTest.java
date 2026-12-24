package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

/** The role editor: what it shows of a role, and the role it sends. */
class UiRoleEditorTest {

    private static final String CATALOG = """
            {tools: [{name: 'read_file', group: 'Files', kind: 'READ_ONLY'}, {name: 'bash', group: 'Shell', kind: 'OTHER'}],
             mcp: [{name: 'docs', pattern: 'mcp__docs__*', enabled: true,
                    tools: [{name: 'mcp__docs__search', kind: 'OTHER'}, {name: 'mcp__docs__write', kind: 'OTHER'}]}],
             api: []}""";
    private static final String IMAGES = "[{name: 'base', image: 'base@sha256:1', mode: 'isolated', pinned: true}, {name: 'open', image: 'o:1', mode: 'exposed', pinned: false}]";

    private UiPage page;

    @AfterEach
    void close() {
        page.close();
    }

    /** @param fields replaces the fields of a plain role called dev */
    private void open(String fields) {
        page = UiPage.component(new UiStub(), "RoleEditor", "{catalog: " + CATALOG + ", images: " + IMAGES
                + ", role: {name: 'dev', tools: ['read_file'], readOnly: false, approval: 'ask', users: 0, settings: {}, " + fields + "}}");
    }

    private JsonNode saved() throws Exception {
        JsonNode emitted = RealHttpApp.JSON.readTree(page.outside("emitted"));
        assertEquals(1, emitted.size(), emitted.toString());
        assertEquals("save", emitted.get(0).get(0).asText());
        return emitted.get(0).get(1);
    }

    @Test
    void theEditedRoleIsSent() throws Exception {
        open("settings: {other: {kept: true}}");
        assertTrue(page.disabled("Save role"), "nothing to save");
        assertTrue(page.checked("read_file"));
        assertFalse(page.checked("bash"));

        page.toggle("bash");
        page.toggle("docs");
        page.select("#role-approval", "whitelist");
        page.toggle("Unattended");
        page.toggle("auto");
        page.type("#role-budget-limit", "5");
        page.type("#role-limit-runsPerHour", "10");
        page.type("#role-idp-groups", "engineering\nteam-*");
        page.click("+ Add");
        page.type(".tool-permissions input", "bash");
        page.select(".tool-permissions select", "deny");
        page.click("Save role");

        assertEquals(RealHttpApp.JSON.readTree("""
                {"tools": ["read_file", "bash", "mcp__docs__*"], "readOnly": false, "approval": "whitelist", "unattended": true,
                 "settings": {"other": {"kept": true}, "idp": {"groups": ["engineering", "team-*"], "priority": 100},
                   "allowed-modes": ["default", "plan", "edit"],
                   "cost-budget": {"limitUsd": 5, "period": "month", "warnAtPercent": 80, "action": "block", "unpricedTurnUsd": 0, "blockUnpriced": false},
                   "limits": {"runsPerHour": 10}},
                 "sandbox": {"kind": "none", "scope": null, "network": null, "localFallback": false},
                 "toolPermissions": {"bash": "deny"}}"""), saved());
    }

    @Test
    void aDockerSandboxIsSentWithItsImageAndLimits() throws Exception {
        open("");
        page.select("#role-sandbox-kind", "docker-isolated");
        page.toggle("one per user");
        assertEquals("base (base@sha256:1)", page.text("#role-sb-images option"), "only the images of the mode");
        page.select("#role-sb-images", "base");
        page.type("#role-sb-mem", "512m");
        page.type("#role-sb-ws", "2");
        page.click("Save role");
        JsonNode sandbox = saved().path("sandbox");
        assertEquals("docker-isolated", sandbox.path("kind").asText());
        assertEquals("user", sandbox.path("scope").asText());
        assertEquals("[\"base\"]", sandbox.path("images").toString());
        assertEquals("base", sandbox.path("defaultImage").asText());
        assertEquals("512m", sandbox.at("/limits/memory").asText());
        assertEquals(2 * 1024 * 1024, sandbox.at("/cleanup/maxWorkspaceBytes").asInt());
    }

    @Test
    void oneToolTakenFromAServerKeepsTheOthers() throws Exception {
        open("tools: ['mcp__docs__*']");
        assertTrue(page.checked("mcp__docs__write"));
        page.toggle("mcp__docs__write");
        page.click("Save role");
        assertEquals("[\"mcp__docs__search\"]", saved().path("tools").toString());
    }

    @Test
    void changingTheScopeOfARoleInUseAsksFirst() throws Exception {
        open("users: 2, sandbox: {kind: 'docker-isolated', scope: 'chat'}");
        page.toggle("one per user");
        page.toggle("one per chat");
        page.answerConfirm(false);
        page.click("Save role");
        assertEquals("[]", page.outside("emitted"));
        page.answerConfirm(true);
        page.click("Save role");
        assertTrue(page.outside("confirms").contains("2 user(s)"));
        assertTrue(saved().path("sandbox").path("confirmMigration").asBoolean());
    }

    @Test
    void theAdminRoleKeepsItsTools() {
        open("name: 'admin', fixed: true, tools: ['*']");
        assertTrue(page.checked("bash"));
        assertTrue(page.checkboxDisabled("bash"));
        assertTrue(page.checkboxDisabled("All tools (*)"));
        assertEquals(0, page.count(".btn-danger"));
    }

    @Test
    void onlyAnUnusedRoleCanBeDeleted() {
        open("users: 1");
        assertTrue(page.disabled("Delete role"));
        page.close();
        open("");
        page.click("Delete role");
        assertEquals("[[\"delete\"]]", page.outside("emitted"));
    }
}
