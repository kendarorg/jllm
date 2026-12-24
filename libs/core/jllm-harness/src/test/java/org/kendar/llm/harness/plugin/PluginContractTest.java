package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.auth.ChatPrincipals;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.FileTokenStore;
import org.kendar.llm.harness.auth.LoginRequiredException;
import org.kendar.llm.harness.auth.OAuthSources;
import org.kendar.llm.harness.auth.ProviderTokenLogin;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.plugin.SettingField.Type;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The declaration of the settings, their merge, and the credentials of the user of a call. */
class PluginContractTest {

    @TempDir
    java.nio.file.Path dir;

    private static final ObjectMapper M = new ObjectMapper();

    private static JsonNode j(String s) throws Exception {
        return M.readTree(s.replace('\'', '"'));
    }

    private static final PluginDescriptor D = new PluginDescriptor("test", List.of(
            SettingField.of("limit", Type.INT, "Limit").withDefault(5).withRange(1, 10),
            SettingField.oneOf("mode", "Mode", "a", "b").withDefault("a").withLevels(Level.GLOBAL, Level.ROLE),
            SettingField.of("color", Type.STRING, "Color").withLevels(Level.GLOBAL, Level.ROLE, Level.USER),
            SettingField.of("dir", Type.STRING, "Dir").needsRestart()),
            List.of(new UserConnection("mail", "Mail", UserConnection.Kind.TOKEN, true)), null);

    @Test
    void fieldsRefuseWhatTheyDoNotDeclare() throws Exception {
        SettingField limit = D.field("limit").orElseThrow();
        limit.check(j("3"));
        assertThrows(IllegalArgumentException.class, () -> limit.check(j("11")));
        assertThrows(IllegalArgumentException.class, () -> limit.check(j("1.5")));
        assertThrows(IllegalArgumentException.class, () -> D.field("mode").orElseThrow().check(j("'c'")));
        SettingField size = SettingField.of("s", Type.SIZE, "S");
        size.check(j("'256MB'"));
        size.check(j("1024"));
        assertThrows(IllegalArgumentException.class, () -> size.check(j("'lots'")));
        SettingField secret = SettingField.of("k", Type.SECRET_REF, "K");
        secret.check(j("'env:MY_KEY'"));
        var e = assertThrows(IllegalArgumentException.class, () -> secret.check(j("'hunter2'")));
        assertFalse(e.getMessage().contains("hunter2"));
        assertThrows(IllegalArgumentException.class, () -> secret.withLevels(Level.USER));
        assertThrows(IllegalArgumentException.class, () -> SettingField.of("r", Type.INT, "R").needsRestart()
                .withLevels(Level.GLOBAL, Level.ROLE));
    }

    @Test
    void theMostSpecificValueWinsAndALevelNotDeclaredIsIgnored() throws Exception {
        var merged = PluginMerge.merge(D, j("{'limit':6,'color':'red'}"), List.of(
                new PluginValues.Layer(Level.ROLE, j("{'mode':'b','color':'green','limit':9}")),
                new PluginValues.Layer(Level.USER, j("{'mode':'a','color':'blue','limit':10}"))));
        assertEquals(j("{'limit':6,'mode':'b','color':'blue'}"), merged);
    }

    @Test
    void valuesFollowTheUserOfTheChatAndRestartFieldsKeepTheirStartValue() throws Exception {
        ServiceRegistry services = new ServiceRegistry();
        var own = new PluginServices("p1", D, j("{'dir':'/start','limit':2}"), services);
        assertEquals(2, own.effective("chat-ann").get("limit").asInt());
        services.publish(ChatPrincipals.class, c -> c == null ? null
                : new HarnessPrincipal(c.substring(5), Set.of("dev"), Map.of()));
        services.publish(PluginValues.class, new PluginValues() {
            @Override
            public JsonNode global(String id) {
                return M.createObjectNode().put("limit", 7).put("dir", "/later");
            }

            @Override
            public List<Layer> overrides(String id, String user, Set<String> roles) {
                return "ann".equals(user) ? List.of(new Layer(Level.USER, M.createObjectNode().put("color", "blue")))
                        : List.of();
            }
        });
        assertEquals(7, own.effective("chat-ann").get("limit").asInt());
        assertEquals("/start", own.effective("chat-ann").get("dir").asText());
        assertEquals("blue", own.effective("chat-ann").get("color").asText());
        assertFalse(own.effective("chat-bob").has("color"));
        assertFalse(own.effective((String) null).has("color"));
    }

    @Test
    void aPluginGetsTheTokenOfTheUserOfTheChatOnly() throws Exception {
        var store = new FileTokenStore(dir);
        var oauth = OAuthSources.from(List.of(), List.of(), List.of(), store, HttpClient.newHttpClient(), M, true);
        oauth.resolver().callerRequired(true);
        ServiceRegistry services = new ServiceRegistry();
        services.publish(OAuthSources.class, oauth);
        services.publish(ChatPrincipals.class, c -> c == null ? null : HarnessPrincipal.of(c.substring(5)));
        var own = new PluginServices("p1", D, M.createObjectNode(), services);
        assertThrows(IllegalStateException.class, () -> own.headers("chat-ann", "mail"));
        oauth.addPlugins(PluginServices.configured("p1", D, null, n -> null, w -> fail(w)));
        store.put("ann", "plugin:p1:mail", ProviderTokenLogin.token("ann-key"));
        store.put(null, "plugin:p1:mail", ProviderTokenLogin.token("shared-key"));
        assertEquals(Map.of("Authorization", "Bearer ann-key"), own.headers("chat-ann", "mail"));
        assertEquals("plugin:p1:mail", assertThrows(LoginRequiredException.class,
                () -> own.headers("chat-bob", "mail")).source());
        assertThrows(LoginRequiredException.class, () -> own.headers((String) null, "mail"));
        assertThrows(IllegalArgumentException.class, () -> own.headers("chat-ann", "other"));
        assertTrue(oauth.names().contains("plugin:p1:mail"));
        assertTrue(oauth.perUser("plugin:p1:mail"));
        assertFalse(oauth.needsRedirect("plugin:p1:mail"));
    }

    @Test
    void anOAuthConnectionBringsItsFieldsAndNeedsThemSet() throws Exception {
        var d = new PluginDescriptor("test", null,
                List.of(new UserConnection("crm", "CRM", UserConnection.Kind.OAUTH, true)), null);
        assertTrue(d.field("crmClientSecret").orElseThrow().restart());
        List<String> warnings = new ArrayList<>();
        assertTrue(PluginServices.configured("p1", d, null, n -> null, warnings::add).isEmpty());
        JsonNode set = j("{'crmIssuer':'https://idp','crmClientId':'id','crmClientSecret':'env:S'}");
        assertTrue(PluginServices.configured("p1", d, set, n -> null, warnings::add).isEmpty());
        assertEquals(2, warnings.size());
        var c = PluginServices.configured("p1", d, set, n -> "x", warnings::add).get(0);
        assertEquals("x", c.oauth().clientSecret());
        assertTrue(c.needsRedirect());
    }

    static final class Paged implements WebPlugin {
        @Override
        public String id() {
            return "paged";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("test", null, null, new UiEntry("Page", null, "/pluginpage/", "index.html"));
        }

        @Override
        public void install(WebContext context) {
        }
    }

    @Test
    void onlyTheFilesOfThePageOfALoadedPluginAreServed() throws Exception {
        PluginCatalog catalog = new PluginCatalog();
        catalog.add(new Paged(), "classpath");
        assertTrue(catalog.page("paged", "index.html").isEmpty());
        catalog.loaded("paged");
        assertEquals("<p>page</p>", new String(catalog.page("paged", "index.html").orElseThrow()).strip());
        for (String bad : List.of("", "/index.html", "../pluginpage/index.html", "sub", "sub/", "sub/../index.html",
                "..\\index.html", ".hidden", "missing.js")) {
            assertTrue(catalog.page("paged", bad).isEmpty(), bad);
        }
        assertTrue(catalog.page("paged", "sub/a.js").isPresent());
        assertThrows(IllegalArgumentException.class, () -> new UiEntry("Page", null, "/", "index.html"));
    }
}
