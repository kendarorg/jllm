package org.kendar.llm.web;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.MenuItem;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginMenu;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.testui.UiPage;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The menu items of a plugin in the whole UI, on the real server under a context path, which also serves their files. */
class UiPluginMenuTest {

    private static final class Probe implements HarnessPlugin {
        @Override
        public String id() {
            return "menuprobe";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("Has menu items.", null, null, new PluginMenu("/menuprobe/", List.of(
                    new MenuItem("gone", "Gone", null, 3, "screens/gone.js"),
                    new MenuItem("broken", "Broken", null, 2, "screens/broken.js"),
                    new MenuItem("gauge", "Gauge", "G", 1, "screens/gauge.js")), "gauge.css", "start.js"));
        }

        @Override
        public void install(PluginRegistrar registrar) {
        }
    }

    @TempDir
    static Path home;
    private static UiServer server;

    @BeforeAll
    static void start() {
        server = new UiServer(home, "/jllm", new Probe());
    }

    @AfterAll
    static void stop() {
        if (server != null) server.close();
    }

    private static UiPage openChat() {
        UiPage page = server.openChat();
        page.waitForText("header", "Broken");
        page.until("the script of the plugin", () -> page.count(".menu-badge") == 1);
        return page;
    }

    @Test
    void theItemsAreInTheMenuInTheirOrderAndOpenTheirComponent() {
        try (UiPage page = openChat()) {
            String menu = page.text("header");
            assertTrue(menu.contains("Settings Skills GGauge2 Broken Gone Administration"), menu);
            assertEquals(1, page.count("link[href='plugins/menuprobe/ui/gauge.css']"));
            page.clickAt(".whoami button:nth-of-type(3)");
            page.waitForText(".gauge", "(admin) reads everything");
            assertEquals(0, page.count(".chat-layout"));
            page.click("Chats");
            assertEquals(0, page.count(".gauge"));
            assertEquals(1, page.count(".composer textarea"), "the chat was kept");
        }
    }

    @Test
    void theScriptOfThePluginShowsABadgeAndANoticeThatOpensTheItem() {
        try (UiPage page = openChat()) { // no screen of the plugin was opened
            assertEquals("2", page.text(".menu-badge"));
            assertEquals(1, page.count(".menu-badge[aria-label='2 alarms']"));
            assertEquals("2 alarms are ringing Open", page.text(".menu-notice"));
            page.click("Open");
            page.waitForText(".gauge", "reads everything");
            page.click("Silence");
            assertEquals("Silenced", page.text("#toast"));
            assertEquals(0, page.count(".menu-badge"));
            page.click("Chats");
            assertEquals(0, page.count(".menu-notice"));
        }
    }

    @Test
    void anItemIsOpenedWithAParameterFromElsewhere() {
        try (UiPage page = openChat()) {
            page.call("host.js", "m => m.openItem('menuprobe/gauge', 'heat')");
            page.waitForText(".gauge", "reads heat");
            page.click("Pressure");
            page.waitForText(".gauge", "reads pressure");
            page.call("host.js", "m => m.updateItem('menuprobe/gauge', {hidden: true})");
            assertFalse(page.text("header").contains("Gauge"));
            page.call("host.js", "m => m.openItem('menuprobe/other')");
            assertTrue(page.text("body").contains("This screen is not available."));
        }
    }

    @Test
    void aFailingComponentLeavesTheRestWorking() {
        try (UiPage page = openChat()) {
            page.click("Broken");
            page.waitForText("[role=alert]", "The screen Broken failed: no setup today");
            assertFalse(page.takeErrors().isEmpty(), "told to the developer too");
            page.click("Gone");
            page.waitForText("[role=alert]", "The screen Gone failed:");
            page.takeErrors();
            page.call("host.js", "m => m.openItem('menuprobe/gauge')");
            page.waitForText(".gauge", "(admin)");
            page.click("Break");
            page.waitForText("[role=alert]", "The screen Gauge failed: the needle broke");
            page.takeErrors();
            assertEquals(1, page.count(".gauge"), "the screen stays");
            page.click("Settings");
            page.until("the settings", () -> page.text("body").contains("Password"));
            page.click("Chats");
            page.type(".composer textarea", "still there");
            page.click("Send");
            page.waitForText(".stream", "echo still there");
        }
    }
}
