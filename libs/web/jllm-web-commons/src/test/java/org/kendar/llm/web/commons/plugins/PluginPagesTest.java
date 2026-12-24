package org.kendar.llm.web.commons.plugins;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.MenuItem;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginMenu;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginSwitch;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.web.commons.ApiException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PluginPagesTest {

    /** A plugin with a menu, and the switch of the host. */
    private static PluginPages pages(ServiceRegistry services, boolean loaded) {
        PluginCatalog c = PluginCatalog.of(services);
        c.add(new HarnessPlugin() {
            @Override
            public String id() {
                return "probe";
            }

            @Override
            public PluginDescriptor describe() {
                return new PluginDescriptor("Has a menu.", null, null, new PluginMenu("/probeui/", List.of(
                        new MenuItem("one", "One", "1", 5, "assets/app.js"), new MenuItem("two", "Two", null, 3, "two.js")),
                        "app.css", "start.js"));
            }

            @Override
            public void install(PluginRegistrar registrar) {
            }
        }, "code");
        if (loaded) c.loaded("probe");
        return new PluginPages(c);
    }

    private static void missing(PluginPages pages, String path) {
        assertEquals(404, assertThrows(ApiException.class, () -> pages.file(path), path).status());
    }

    @Test
    void theMenuItemsOfARunningPluginAreListedAndTheirFolderIsServed() {
        ServiceRegistry services = new ServiceRegistry();
        PluginPages pages = pages(services, true);
        assertEquals(List.of(Map.of("id", "probe", "style", "plugins/probe/ui/app.css", "script", "plugins/probe/ui/start.js",
                "items", List.of(Map.of("id", "one", "label", "One", "icon", "1", "order", 5, "url", "plugins/probe/ui/assets/app.js"),
                        Map.of("id", "two", "label", "Two", "order", 3, "url", "plugins/probe/ui/two.js")))), pages.list());
        assertEquals("text/javascript;charset=UTF-8", pages.file("/plugins/probe/ui/assets/app.js").contentType());

        services.publish(PluginSwitch.class, id -> false);
        assertEquals(List.of(), pages.list());
        missing(pages, "/plugins/probe/ui/assets/app.js");
    }

    @Test
    void aFileHasTheTypeOfItsName() {
        assertEquals("text/css;charset=UTF-8", PluginPages.contentType("app.css"));
        assertEquals("font/woff2", PluginPages.contentType("a/b.WOFF2"));
        assertEquals("application/octet-stream", PluginPages.contentType("a.b/noextension"));
    }

    @Test
    void nothingElseIsServed() {
        PluginPages pages = pages(new ServiceRegistry(), true);
        for (String p : List.of("/plugins/probe/ui/", "/plugins/probe/ui/assets", "/plugins/probe/ui/two.js", // declared, not in the jar
                "/plugins/probe/ui/../assets/app.js", "/plugins/probe/ui/../probeui/assets/app.js", "/plugins/probe/ui/assets/../assets/app.js",
                "/plugins/probe/ui/%2e%2e/application.properties", "/plugins/probe/ui/assets%2fapp.js", "/plugins/probe/ui/..%2fassets/app.js",
                "/plugins/probe/ui/%252e%252e/x", "/plugins/probe/ui/assets%252fapp.js", "/plugins/probe/ui/assets%5capp.js",
                "/plugins/probe/ui/assets\\app.js", "/plugins/probe/ui//assets/app.js", "/plugins/probe/ui/https://evil.test/app.js",
                "/plugins/probe/ui/assets/app.js;x=1", "/plugins/probe/ui/..;/assets/app.js", "/plugins/probe/ui/.hidden",
                "/plugins/other/ui/assets/app.js", "/plugins/../ui/assets/app.js", "/x/plugins/probe/ui/assets/app.js")) {
            missing(pages, p);
        }
        PluginPages off = pages(new ServiceRegistry(), false);
        missing(off, "/plugins/probe/ui/assets/app.js");
        assertEquals(List.of(), off.list());
    }
}
