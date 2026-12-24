package org.kendar.llm.web;

import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.testui.UiHttp;
import org.kendar.llm.testui.UiPage;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The application with the offline {@code fake} model, for the UI over HTTP; the administrator has chosen a password. */
final class UiServer implements AutoCloseable {

    static final String PASSWORD = "a-long-new-password";

    final ConfigurableApplicationContext context;
    private final String path;

    /** @param path the context path: empty, or {@code /jllm} */
    UiServer(Path home, String path, HarnessPlugin plugin) {
        this.path = path;
        context = RealHttpApp.start(home, "w", null, List.of(plugin), "--jllm.provider=fake", "--server.servlet.context-path=" + path,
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

    UiPage open() {
        UiPage page = UiPage.application(new UiHttp(Integer.parseInt(context.getEnvironment().getProperty("local.server.port")), path));
        page.until("the sign-in form", () -> page.count("#signin-id") == 1);
        return page;
    }

    static void signIn(UiPage page, String password) {
        page.type("#signin-id", "admin");
        page.type("#signin-password", password);
        page.click("Sign in");
    }

    UiPage openChat() {
        UiPage page = open();
        signIn(page, PASSWORD);
        page.waitForText(".sidebar", "New chat");
        page.click("+ New chat");
        page.until("the composer", () -> page.count(".composer textarea") == 1);
        return page;
    }

    @Override
    public void close() {
        context.close();
    }
}
