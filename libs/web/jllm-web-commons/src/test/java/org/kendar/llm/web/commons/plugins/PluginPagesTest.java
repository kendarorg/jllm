package org.kendar.llm.web.commons.plugins;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.UiEntry;
import org.kendar.llm.web.commons.ApiException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PluginPagesTest {

    private static PluginCatalog catalog(boolean loaded) {
        PluginCatalog c = PluginCatalog.of(new ServiceRegistry());
        c.add(new HarnessPlugin() {
            @Override
            public String id() {
                return "probe";
            }

            @Override
            public PluginDescriptor describe() {
                return new PluginDescriptor("Has a page.", null, null, new UiEntry("Probe", null, "/probeui/", "index.html"));
            }

            @Override
            public void install(PluginRegistrar registrar) {
            }
        }, "code");
        if (loaded) c.loaded("probe");
        return c;
    }

    private static void missing(PluginPages pages, String path) {
        assertEquals(404, assertThrows(ApiException.class, () -> pages.file(path), path).status());
    }

    @Test
    void theFilesOfALoadedPluginAreServedWithTheirType() {
        PluginPages pages = new PluginPages(catalog(true), null);
        assertEquals(List.of(Map.of("id", "probe", "label", "Probe", "url", "plugins/probe/ui/index.html")), pages.list());
        PluginPages.File index = pages.file("/plugins/probe/ui/index.html");
        assertEquals("text/html;charset=UTF-8", index.contentType());
        assertTrue(new String(index.body(), StandardCharsets.UTF_8).contains("app.js"));
        assertEquals("text/javascript;charset=UTF-8", pages.file("/plugins/probe/ui/assets/app.js").contentType());
        assertEquals("font/woff2", PluginPages.contentType("a/b.WOFF2"));
        assertEquals("application/octet-stream", PluginPages.contentType("a.b/noextension"));
    }

    @Test
    void nothingElseIsServed() {
        PluginPages pages = new PluginPages(catalog(true), null);
        for (String p : List.of("/plugins/probe/ui/", "/plugins/probe/ui/assets", "/plugins/probe/ui/missing.js",
                "/plugins/probe/ui/../index.html", "/plugins/probe/ui/assets/../index.html",
                "/plugins/probe/ui/%2e%2e/application.properties", "/plugins/probe/ui/..%2findex.html",
                "/plugins/probe/ui/%252e%252e/x", "/plugins/probe/ui/assets%5capp.js", "/plugins/probe/ui/assets\\app.js",
                "/plugins/probe/ui//index.html", "/plugins/probe/ui/index.html;x=1", "/plugins/probe/ui/.hidden",
                "/plugins/other/ui/index.html", "/plugins/../ui/index.html", "/x/plugins/probe/ui/index.html")) {
            missing(pages, p);
        }
        PluginPages off = new PluginPages(catalog(false), null);
        missing(off, "/plugins/probe/ui/index.html");
        assertEquals(List.of(), off.list());
    }

    @Test
    void thePolicyNamesThisPluginsFilesAndKeepsThePageIsolated() {
        String p = new PluginPages(catalog(true), null).policy("probe", "http://localhost:8080", "/jllm");
        String own = "http://localhost:8080/jllm/plugins/probe/ui/";
        for (String d : List.of("default-src 'none'", "script-src " + own + ";", "style-src " + own + " 'unsafe-inline'",
                "img-src " + own, "font-src " + own, "connect-src 'none'", "form-action 'none'", "base-uri 'none'",
                "frame-ancestors 'self'", "sandbox allow-scripts allow-forms")) {
            assertTrue(p.contains(d), d + " in " + p);
        }
        assertFalse(p.contains("allow-same-origin"));
        String proxied = new PluginPages(catalog(true), "https://ai.example/x").policy("probe", "http://inner:8080", "");
        assertTrue(proxied.contains("script-src http://inner:8080/plugins/probe/ui/ https://ai.example/x/plugins/probe/ui/;"), proxied);
        String forged = new PluginPages(catalog(true), null).policy("probe", "http://a; script-src *", "");
        assertTrue(forged.contains("script-src 'self';") && !forged.contains("*"), forged);
    }
}
