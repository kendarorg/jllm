package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.auth.LoginRequiredException;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.MenuItem;
import org.kendar.llm.harness.plugin.PluginConnections;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginMenu;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginSettings;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.UserConnection;
import org.kendar.llm.harness.plugin.WebContext;
import org.kendar.llm.harness.plugin.WebPlugin;
import org.kendar.llm.harness.plugin.WebRequest;
import org.kendar.llm.web.RealHttpApp.Client;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The plugins over real HTTP: settings per level, tokens of the connections, and the files of the menu items. */
class PluginSettingsWebTest {

    private static final class UiProbe implements HarnessPlugin {
        PluginSettings settings;
        PluginConnections connections;

        @Override
        public String id() {
            return "uiprobe";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("Has a menu item, settings and two tokens.", List.of(
                    SettingField.of("greeting", SettingField.Type.STRING, "Greeting").withDefault("hello")
                            .withLevels(SettingField.Level.GLOBAL, SettingField.Level.ROLE, SettingField.Level.USER),
                    SettingField.of("limit", SettingField.Type.INT, "Limit").withDefault(5)
                            .withLevels(SettingField.Level.GLOBAL, SettingField.Level.ROLE)),
                    List.of(new UserConnection("own", "Own account", UserConnection.Kind.TOKEN, true),
                            new UserConnection("team", "Team account", UserConnection.Kind.TOKEN, false)),
                    new PluginMenu("/menuprobe/", List.of(new MenuItem("gauge", "Gauge", "G", 1, "screens/gauge.js")), "gauge.css", null));
        }

        @Override
        public void install(PluginRegistrar registrar) {
            settings = registrar.pluginSettings();
            connections = registrar.connections();
        }
    }

    /** A plugin of the web application only: it is loaded after the harness. */
    public static final class WebProbe implements WebPlugin {
        @Override
        public String id() {
            return "webprobe";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("Its users enter a token.", null,
                    List.of(new UserConnection("own", "Own account", UserConnection.Kind.TOKEN, true)), null);
        }

        @Override
        public void install(WebContext context) {
        }
    }

    @TempDir
    Path home;

    private static JsonNode json(HttpResponse<String> r) throws Exception {
        assertEquals(200, r.statusCode(), r.body());
        return RealHttpApp.JSON.readTree(r.body());
    }

    private static WebRequest as(User u) {
        return new WebRequest("GET", "/", Map.of(), Map.of(), null, u.id(), u.admin(), u.roles());
    }

    private static JsonNode source(JsonNode list, String source) {
        for (JsonNode s : list.path("sources")) if (source.equals(s.path("source").asText())) return s;
        return null;
    }

    @Test
    void settingsAndTokensStayWithTheirLevelAndTheirUser() throws Exception {
        UiProbe probe = new UiProbe();
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w", null, List.of(probe))) {
            User poweru = c.getBean(UserRepository.class).find("poweru").orElseThrow();
            User root = c.getBean(UserRepository.class).find("admin").orElseThrow();
            Client admin = new Client(c);
            Client user = new Client(c);
            assertEquals(401, user.send("GET", "/api/plugins", null).statusCode());
            assertEquals(401, user.send("GET", "/api/me/plugins", null).statusCode());
            assertEquals(200, admin.login("admin", "admin"));
            assertEquals(200, user.login("poweru", "poweru"));

            // administrators only, and every plugin of the application has a description
            assertEquals(403, user.send("GET", "/api/admin/plugins", null).statusCode());
            assertEquals(403, user.send("PUT", "/api/admin/plugins/uiprobe", "{\"settings\":{\"limit\":1}}").statusCode());
            assertEquals(403, user.send("PUT", "/api/admin/roles/" + poweru.role() + "/plugins/uiprobe", "{}").statusCode());
            JsonNode all = json(admin.send("GET", "/api/admin/plugins", null)).path("plugins");
            assertTrue(all.size() > 1);
            for (JsonNode p : all) {
                assertFalse(p.path("description").asText().isBlank(), p.toString());
                assertFalse(p.path("source").asText().matches(".*[/\\\\].*"), p.toString());
            }

            // each level
            assertEquals(200, admin.send("PUT", "/api/admin/roles/" + poweru.role() + "/plugins/uiprobe",
                    "{\"settings\":{\"greeting\":\"role\"}}").statusCode());
            assertEquals("role", probe.settings.effective(as(poweru)).path("greeting").asText());
            assertEquals("hello", probe.settings.effective(as(root)).path("greeting").asText());
            assertEquals(200, user.send("PUT", "/api/me/plugins/uiprobe", "{\"settings\":{\"greeting\":\"mine\"}}").statusCode());
            assertEquals("mine", probe.settings.effective(as(poweru)).path("greeting").asText());
            HttpResponse<String> own = user.send("PUT", "/api/me/plugins/uiprobe", "{\"settings\":{\"limit\":99}}");
            assertEquals(400, own.statusCode());
            assertTrue(RealHttpApp.JSON.readTree(own.body()).path("error").asText().contains("limit"), own.body());
            assertEquals(5, probe.settings.effective(as(poweru)).path("limit").asInt());

            // a lock
            json(admin.send("PUT", "/api/admin/plugins/uiprobe", "{\"locked\":{\"greeting\":true}}"));
            assertEquals(403, user.send("PUT", "/api/me/plugins/uiprobe", "{\"settings\":{\"greeting\":\"x\"}}").statusCode());
            assertEquals("role", probe.settings.effective(as(poweru)).path("greeting").asText());
            json(admin.send("PUT", "/api/admin/plugins/_role-order", "{\"order\":[\"" + poweru.role() + "\"]}"));
            assertEquals(poweru.role(), json(admin.send("GET", "/api/admin/plugins/_role-order", null)).at("/order/0").asText());

            // tokens
            String mine = "/api/oauth/plugin:uiprobe:own/token";
            assertThrows(LoginRequiredException.class, () -> probe.connections.headers(as(poweru), "own"));
            assertEquals(204, user.send("PUT", mine, "{\"key\":\"token-of-poweru\"}").statusCode());
            assertEquals(Map.of("Authorization", "Bearer token-of-poweru"), probe.connections.headers(as(poweru), "own"));
            assertThrows(LoginRequiredException.class, () -> probe.connections.headers(as(root), "own"), "not another user's");
            assertEquals(400, admin.send("PUT", mine + "?shared=true", "{\"key\":\"x\"}").statusCode());
            String team = "/api/oauth/plugin:uiprobe:team/token";
            assertEquals(403, user.send("PUT", team, "{\"key\":\"x\"}").statusCode());
            assertEquals(403, user.send("PUT", team + "?shared=true", "{\"key\":\"x\"}").statusCode());
            assertEquals(204, admin.send("PUT", team + "?shared=true", "{\"key\":\"token-of-the-team\"}").statusCode());
            assertEquals(Map.of("Authorization", "Bearer token-of-the-team"), probe.connections.headers(as(poweru), "team"));

            JsonNode listed = json(user.send("GET", "/api/oauth", null));
            assertFalse(listed.toString().contains("token-of"));
            JsonNode s = source(listed, "plugin:uiprobe:own");
            assertEquals("uiprobe", s.path("plugin").asText());
            assertEquals("Own account", s.path("label").asText());
            assertEquals("token", s.path("kind").asText());
            assertTrue(s.path("perUser").asBoolean() && s.path("connected").asBoolean() && s.path("canSetToken").asBoolean());
            assertNull(source(listed, "plugin:uiprobe:team"), "the shared login is the administrator's");
            JsonNode forAdmin = json(admin.send("GET", "/api/oauth", null));
            assertFalse(source(forAdmin, "plugin:uiprobe:own").path("connected").asBoolean());
            assertTrue(source(forAdmin, "plugin:uiprobe:team").path("connected").asBoolean());
            assertEquals(204, user.send("DELETE", "/api/oauth/plugin:uiprobe:own", null).statusCode());
            assertThrows(LoginRequiredException.class, () -> probe.connections.headers(as(poweru), "own"));
        }
    }

    @Test
    void theLoginsOfAWebPluginAreCheckedAtTheStartAndBeforeItIsEnabled() throws Exception {
        Path services = Files.createDirectories(home.resolve("cp/META-INF/services"));
        Files.writeString(services.resolve(WebPlugin.class.getName()), WebProbe.class.getName());
        Files.createDirectories(home.resolve("webauth/users"));
        Files.writeString(home.resolve("webauth/users/admin.json"), "{\"name\":\"admin\",\"role\":\"admin\",\"credentials\":{}}");
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader found = new URLClassLoader(new URL[]{home.resolve("cp").toUri().toURL()}, before)) {
            Thread.currentThread().setContextClassLoader(found);
            try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w", "--jllm.store=file")) {
                Client admin = new Client(c);
                assertEquals(200, admin.login("admin", "admin"));
                HttpResponse<String> r = admin.send("PUT", "/api/admin/plugins/webprobe", "{\"enabled\":true}");
                assertEquals(400, r.statusCode(), r.body());
                assertTrue(r.body().contains("JLLM_TOKEN_KEY"), r.body());
            }
            Throwable e = assertThrows(Exception.class, () -> RealHttpApp.start(home, "w2", "--jllm.store=file",
                    "--jllm.plugins.webprobe.enabled=true").close());
            while (e.getCause() != null) e = e.getCause();
            assertTrue(e.getMessage().contains("plugin:webprobe:own") && e.getMessage().contains("JLLM_TOKEN_KEY"), e.getMessage());
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    @Test
    void theFilesOfAMenuArePublicAndHaveTheHeadersOfTheWebUi() throws Exception {
        String files = "/plugins/uiprobe/ui/";
        for (String configured : new String[]{"", "off"}) {
            try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w" + configured, null, List.of(new UiProbe()),
                    "--server.servlet.context-path=/jllm", "--jllm.web.content-security-policy=" + configured)) {
                Client cl = new Client(c);
                HttpResponse<String> index = cl.send("GET", "/", null);
                HttpResponse<String> js = cl.send("GET", files + "screens/gauge.js", null); // nobody is signed in
                assertEquals(200, js.statusCode());
                assertEquals("text/javascript;charset=UTF-8", header(js, "Content-Type"));
                assertEquals("no-cache", header(js, "Cache-Control"));
                assertEquals("nosniff", header(js, "X-Content-Type-Options"));
                assertTrue(js.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
                for (String name : List.of("Content-Security-Policy", "Referrer-Policy", "Permissions-Policy")) {
                    assertEquals(index.headers().allValues(name), js.headers().allValues(name));
                }
                List<String> policy = js.headers().allValues("Content-Security-Policy");
                assertEquals(configured.isEmpty() ? 1 : 0, policy.size());
                if (configured.isEmpty()) assertTrue(policy.get(0).contains("default-src 'self'") && policy.get(0).contains("frame-ancestors 'none'"));
                assertEquals("text/css;charset=UTF-8", header(cl.send("GET", files + "gauge.css", null), "Content-Type"));

                assertEquals(200, cl.login("admin", "admin"));
                HttpResponse<String> listed = cl.send("GET", "/api/plugins", null);
                assertEquals("no-store", header(listed, "Cache-Control"));
                JsonNode probe = null;
                for (JsonNode p : json(listed)) if ("uiprobe".equals(p.path("id").asText())) probe = p;
                assertNotNull(probe, listed.body());
                assertEquals("{\"id\":\"uiprobe\",\"items\":[{\"id\":\"gauge\",\"label\":\"Gauge\",\"icon\":\"G\",\"order\":1,"
                        + "\"url\":\"plugins/uiprobe/ui/screens/gauge.js\"}],\"style\":\"plugins/uiprobe/ui/gauge.css\"}", probe.toString());
                assertEquals(404, cl.send("GET", "/api/plugins/nope/x", null).statusCode(), "the calls of a plugin keep their route");

                int port = URI.create(cl.base).getPort();
                assertTrue(raw(port, "/jllm" + files + "gauge.css").startsWith("HTTP/1.1 200"));
                for (String path : List.of("../../application.properties", "%2e%2e/application.properties", "..%2fapplication.properties",
                        "%2e%2e%2f%2e%2e%2fapplication.properties", "%252e%252e/application.properties", "..%252fapplication.properties",
                        "..;/application.properties", "..%5capplication.properties", "..\\application.properties", "screens%5cgauge.js",
                        "screens%2fgauge.js", "screens%252fgauge.js", "screens/../gauge.css", "x/../gauge.css", "/gauge.css", "https://evil.test/a.js",
                        "gauge.css;x=1", "", "screens", "a" + "/a".repeat(3000))) {
                    String answer = raw(port, "/jllm" + files + path);
                    assertTrue(answer.matches("(?s)HTTP/1.1 40[04].*"), path + ": " + answer.lines().findFirst().orElse(""));
                }
                for (String path : List.of("/plugins/uiprobe/ui", "/plugins/nope/ui/gauge.css")) {
                    assertTrue(raw(port, "/jllm" + path).startsWith("HTTP/1.1 404"), path);
                }
            }
        }
    }

    private static String header(HttpResponse<?> r, String name) {
        return r.headers().firstValue(name).orElse("");
    }

    /** The path as written: an HTTP client would normalize it. */
    private static String raw(int port, String path) throws Exception {
        try (Socket s = new Socket("localhost", port)) {
            OutputStream out = s.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: localhost:" + port + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
