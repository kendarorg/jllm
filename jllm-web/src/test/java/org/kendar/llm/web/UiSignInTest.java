package org.kendar.llm.web;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.testui.UiPage;
import org.kendar.llm.testui.UiStub;

import static org.junit.jupiter.api.Assertions.*;

class UiSignInTest {

    private final UiStub server = new UiStub()
            .answer("GET", "/api/auth/config", 200, "{\"password\":true}")
            .answer("GET", "/api/maintenance", 200, "{\"mode\":\"OFF\"}");
    private UiPage page;

    private void open() {
        page = UiPage.component(server, "SignIn", "{}");
    }

    @AfterEach
    void close() {
        page.close();
    }

    @Test
    void signsInWithTheTrimmedLogin() {
        server.answer("POST", "/api/login", 200, "{\"id\":\"rita\"}");
        open();
        assertTrue(page.disabled("Sign in"));
        page.type("#signin-id", " rita ");
        assertTrue(page.disabled("Sign in"), "no password yet");
        page.type("#signin-password", "secret");
        page.click("Sign in");
        assertEquals("[{\"id\":\"rita\",\"password\":\"secret\"}]", server.sent("POST", "/api/login").toString());
        assertEquals("[[\"signed-in\",{\"id\":\"rita\"}]]", page.outside("emitted"));
    }

    @Test
    void aRefusedSignInShowsWhyAndForgetsThePassword() {
        server.answer("POST", "/api/login", 401, "{\"error\":\"Wrong login or password\"}");
        open();
        page.type("#signin-id", "rita");
        page.type("#signin-password", "nope");
        page.press("Enter");
        assertEquals("Wrong login or password", page.text("[role=alert]"));
        assertEquals("rita", page.value("#signin-id"));
        assertEquals("", page.value("#signin-password"));
        assertTrue(page.disabled("Sign in"));
        assertEquals("[]", page.outside("emitted"));
    }

    @Test
    void onlyTheIdentityProvider() {
        server.answer("GET", "/api/auth/config", 200, "{\"password\":false,\"oidc\":{\"name\":\"Corp\",\"loginUrl\":\"/api/auth/oidc\"}}");
        open();
        assertEquals(0, page.count("form"));
        assertEquals("Sign in with Corp", page.text("a[href='/api/auth/oidc']"));
    }

    @Test
    void maintenanceIsAnnounced() {
        server.answer("GET", "/api/maintenance", 200, "{\"mode\":\"ON\",\"message\":\"Back at noon\"}");
        open();
        assertTrue(page.text("[role=alert]").contains("Back at noon"));
    }
}
