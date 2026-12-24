package org.kendar.llm.web;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.tools.SimpleTool;
import org.kendar.llm.harness.tools.ToolKind;
import org.kendar.llm.testui.UiHttp;
import org.kendar.llm.testui.UiPage;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The whole UI on the real server over HTTP, with the offline {@code fake} model: what a user does first. */
class UiApplicationTest {

    private static final String PASSWORD = "a-long-new-password";

    /** A tool that needs an approval and records its runs. */
    private static final class Doorbell implements HarnessPlugin {
        final List<String> rung = new CopyOnWriteArrayList<>();

        @Override
        public String id() {
            return "doorbell";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("Rings.", List.of(), List.of(), null);
        }

        @Override
        public void install(PluginRegistrar registrar) {
            var schema = RealHttpApp.JSON.createObjectNode().put("type", "object");
            schema.putObject("properties").putObject("who").put("type", "string");
            schema.putArray("required").add("who");
            registrar.tool(new SimpleTool("ring", "Rings.", schema, "doorbell", ToolKind.OTHER, (c, input) -> {
                rung.add(input.path("who").asText());
                return "rang for " + input.path("who").asText();
            }));
        }
    }

    private static final Doorbell DOORBELL = new Doorbell();

    @TempDir
    static Path home;
    private static ConfigurableApplicationContext server;

    @BeforeAll
    static void start() {
        server = RealHttpApp.start(home, "w", null, List.of(DOORBELL), "--jllm.provider=fake",
                "--server.shutdown=immediate"); // otherwise it waits for the event streams
        try (UiPage page = open()) { // the first sign-in has to choose a password
            signIn(page, "admin");
            page.waitForText("body", "Choose a new password");
            assertEquals(0, page.count(".sidebar"));
            page.type("#fp-current", "admin");
            page.type("#fp-next", PASSWORD);
            page.type("#fp-repeat", PASSWORD);
            page.click("Change password");
            page.waitForText(".sidebar", "New chat");
        }
    }

    @AfterAll
    static void stop() {
        if (server != null) server.close();
    }

    private static UiPage open() {
        UiPage page = UiPage.application(new UiHttp(Integer.parseInt(server.getEnvironment().getProperty("local.server.port"))));
        page.until("the sign-in form", () -> page.count("#signin-id") == 1);
        return page;
    }

    private static void signIn(UiPage page, String password) {
        page.type("#signin-id", "admin");
        page.type("#signin-password", password);
        page.click("Sign in");
    }

    private static UiPage openChat() {
        UiPage page = open();
        signIn(page, PASSWORD);
        page.waitForText(".sidebar", "New chat");
        page.click("+ New chat");
        page.until("the composer", () -> page.count(".composer textarea") == 1);
        return page;
    }

    private static void say(UiPage page, String text) {
        page.until("the end of the run", () -> page.text(".toolbar .status").isEmpty());
        page.type(".composer textarea", text);
        page.click("Send");
    }

    @Test
    void aWrongPasswordIsRefusedAndTheRightOneOpensTheChats() {
        try (UiPage page = open()) {
            signIn(page, "wrong");
            page.until("the refusal", () -> page.count(".signin [role=alert]") == 1);
            assertEquals(0, page.count(".sidebar"));
            page.type("#signin-password", PASSWORD);
            page.click("Sign in");
            page.waitForText("header", "(admin)");
            assertEquals(0, page.count(".signin"));
            page.click("Sign out");
            page.until("the page is loaded again", () -> page.outside("reloads").equals("1"));
        }
    }

    @Test
    void aMessageIsAnsweredOnce() {
        try (UiPage page = openChat()) {
            say(page, "hello there");
            page.waitForText(".stream", "echo hello there");
            page.until("the end of the run", () -> page.text(".toolbar .status").isEmpty());
            assertEquals("hello there", page.text(".msg.user"));
            assertEquals("echo hello there", page.text(".msg.assistant .md-body"));
            assertEquals(1, page.count(".session-item.active"));
        }
    }

    /** Has the model call the tool: it asks for the value, then the tool waits for the approval. */
    private static void ring(UiPage page, String who) {
        say(page, "!use ring");
        page.until("the question for the value", () -> page.count(".msg.assistant:not(.streaming)") == 1);
        say(page, who);
        page.until("the approval", () -> page.count(".dialog") == 1);
        assertTrue(page.text(".dialog").contains(who), page.text(".dialog"));
        assertFalse(DOORBELL.rung.contains(who), "not before the approval");
    }

    @Test
    void anApprovedToolRuns() {
        try (UiPage page = openChat()) {
            ring(page, "ann");
            page.click("Approve");
            page.waitForText(".msg.assistant:last-of-type", "rang for ann");
            assertEquals(0, page.count(".dialog"));
            page.clickAt(".toolgroup > summary");
            page.clickAt(".tool > summary");
            assertTrue(page.text(".tout").contains("rang for ann"), page.text(".tout"));
            assertEquals(1, DOORBELL.rung.stream().filter("ann"::equals).count());
        }
    }

    @Test
    void aRejectedToolDoesNotRun() {
        try (UiPage page = openChat()) {
            ring(page, "bob");
            page.click("Reject");
            page.until("the refusal", () -> page.count(".gstatus-err") == 1);
            assertEquals(0, page.count(".dialog"));
            assertFalse(DOORBELL.rung.contains("bob"));
        }
    }

    private static void openRoles(UiPage page) {
        signIn(page, PASSWORD);
        page.waitForText("header", "Administration");
        page.click("Administration");
        page.click("Roles");
        page.waitForText(".role-list", "guest");
    }

    @Test
    void aNewRoleIsEditedSavedAndReadBack() {
        try (UiPage page = open()) {
            openRoles(page);
            page.type(".role-list input", "ringers");
            page.click("Add");
            page.waitForText(".role-editor h3", "ringers");
            page.toggle("ring");
            page.select("#role-approval", "whitelist");
            page.type("#role-limit-chats", "3");
            page.type("#role-budget-limit", "2.5");
            page.click("Save role");
            page.waitForText("#toast", "Role saved");
        }
        try (UiPage page = open()) { // another browser: what it shows comes from the server
            openRoles(page);
            page.click("ringers 0whitelist"); // the users of the role and its badge
            page.waitForText(".role-editor h3", "ringers");
            assertTrue(page.checked("ring"));
            assertFalse(page.checked("read_file"));
            assertEquals("whitelist", page.value("#role-approval"));
            assertEquals("3", page.value("#role-limit-chats"));
            assertEquals("2.5", page.value("#role-budget-limit"));
            assertTrue(page.disabled("Save role"), "nothing changed yet");
        }
    }
}
