package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.SharedTestBackend;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.FileTokenStore;
import org.kendar.llm.harness.auth.TokenCipher;
import org.kendar.llm.harness.auth.TokenStore;
import org.kendar.llm.harness.auth.UserPolicyResolver;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.identity.HarnessIdentity;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginSettings;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.PluginValues;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.plugin.SettingField.Type;
import org.kendar.llm.harness.plugin.UserConnection;
import org.kendar.llm.harness.plugin.WebRequest;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.web.commons.plugins.PluginSettingsApi;
import org.kendar.llm.web.commons.plugins.StoredPluginValues;
import org.kendar.llm.web.commons.users.Permissions;
import org.kendar.llm.web.users.FileRoleRepository;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The plugin settings over a real web harness: global, role and user values, locks, the switch and its checks. */
class PluginSettingsApiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final User ANN = new User("ann", "Ann", "red", null);
    private static final User BOB = new User("bob", "Bob", "blue", null);

    /** Has every kind of field, keeps what the host gave it at the start. */
    private static final class Probe implements HarnessPlugin {
        JsonNode installed;
        PluginSettings live;
        final List<String> audit = new ArrayList<>();

        @Override
        public String id() {
            return "probe";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("Shows its settings.", List.of(
                    SettingField.of("greeting", Type.STRING, "Greeting").withDefault("hello")
                            .withLevels(Level.GLOBAL, Level.ROLE, Level.USER),
                    SettingField.of("limit", Type.INT, "Limit").withDefault(5).withRange(1, 100)
                            .withLevels(Level.GLOBAL, Level.ROLE),
                    SettingField.of("tags", Type.STRING_LIST, "Tags"),
                    SettingField.of("folder", Type.STRING, "Folder").withDefault("a").needsRestart(),
                    SettingField.of("nickname", Type.STRING, "Nickname").withLevels(Level.USER),
                    SettingField.of("key", Type.SECRET_REF, "Key")), null, null);
        }

        @Override
        public void validateSettings(JsonNode s) {
            if (s.path("greeting").asText().equals("bad")) throw new IllegalArgumentException("No bad greetings");
        }

        @Override
        public void install(PluginRegistrar registrar) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void install(PluginRegistrar registrar, JsonNode settings) {
            installed = settings.deepCopy();
            live = registrar.pluginSettings();
            registrar.hook(HookEvent.AUDIT, c -> {
                audit.add(c.input().toString());
                return HookResult.allow();
            });
        }

        JsonNode of(User u) {
            return live.effective(new WebRequest("GET", "/", Map.of(), Map.of(), null, u.id(), u.admin(), u.roles()));
        }
    }

    /** Off in the settings file; its users connect with a login and a token. */
    private static final class Mailer implements HarnessPlugin {
        @Override
        public String id() {
            return "mailer";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("Sends mail.", null,
                    List.of(new UserConnection("mail", "Mail", UserConnection.Kind.OAUTH, true)), null);
        }

        @Override
        public void install(PluginRegistrar registrar) {
        }
    }

    @TempDir
    Path dir;
    private Path store;
    private final List<AgentHarness> open = new ArrayList<>();
    private VirtualConfigWebTest.MemoryProvider config;
    private Permissions permissions;

    @BeforeEach
    void setUp() throws Exception {
        store = dir.resolve("settings.json");
        config = new VirtualConfigWebTest.MemoryProvider(dir.resolve("plugin-data"));
        config.settings = MAPPER.readTree("{\"plugins\":{\"mailer\":{\"enabled\":false},"
                + "\"probe\":{\"settings\":{\"greeting\":\"file\",\"tags\":[\"x\",\"y\"]}}}}");
        config.envAllow(List.of("MAIL_*"));
        java.nio.file.Files.createDirectories(dir.resolve("permissions"));
        permissions = new Permissions(new FileRoleRepository(dir.resolve("permissions"), MAPPER));
        for (String r : List.of("red", "blue")) permissions.save(role(r));
    }

    @AfterEach
    void close() {
        open.forEach(AgentHarness::close);
    }

    private final class Node {
        final Probe probe = new Probe();
        final FileSettingsSink sink = new FileSettingsSink(store);
        final AgentHarness harness;
        final PluginSettingsApi api;

        Node(String name, Cluster cluster, TokenStore tokens, String publicUrl, Map<String, JllmProperties.Plugin> plugins) {
            var p = new JllmProperties("ollama", null, null, null, null, null, null, dir.resolve(name).toString(), null, null,
                    null, null, null, null, null, null, null, null, plugins,
                    new JllmProperties.Web(publicUrl, null, null, null, null, null, null, null));
            HarnessIdentity identity = new HarnessIdentity() {
                @Override
                public UserPolicyResolver policies() {
                    return u -> UserPolicy.NONE;
                }

                @Override
                public org.kendar.llm.harness.auth.CredentialResolver credentials() {
                    return HarnessIdentity.NONE.credentials();
                }

                @Override
                public java.util.function.Function<String, org.kendar.llm.harness.auth.HarnessPrincipal> principals() {
                    return id -> null;
                }

                @Override
                public Path tokenDir() {
                    return dir.resolve("tokens");
                }

                @Override
                public TokenStore tokenStore() {
                    return tokens;
                }
            };
            harness = HarnessFactory.harness(p, null, MAPPER, identity, config, sink, null, null, null, null, null, null,
                    List.of(probe, new Mailer()), new ServiceRegistry());
            open.add(harness);
            api = new PluginSettingsApi(config, sink, harness, permissions, cluster, LoginRequirements.of(harness, p));
        }
    }

    private Node node(String name) {
        return new Node(name, Cluster.memory(), new FileTokenStore(dir.resolve("tokens")), null, null);
    }

    private static Role role(String name) {
        return new Role(name, List.of("*"), false, "ask", false, Map.of(), Map.of());
    }

    private static Map<String, Object> settings(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return Map.of("settings", m);
    }

    private static JsonNode plugin(Map<String, Object> list, String id) {
        for (JsonNode p : MAPPER.valueToTree(list).path("plugins")) if (id.equals(p.path("id").asText())) return p;
        return fail("no " + id + " in " + list);
    }

    private static JsonNode field(JsonNode plugin, String key) {
        for (JsonNode f : plugin.path("fields")) if (key.equals(f.path("key").asText())) return f;
        return fail("no " + key + " in " + plugin);
    }

    private static JsonNode field(Map<String, Object> plugin, String key) {
        return field((JsonNode) MAPPER.valueToTree(plugin), key);
    }

    private static ApiException refused(int status, org.junit.jupiter.api.function.Executable call) {
        ApiException e = assertThrows(ApiException.class, call);
        assertEquals(status, e.status(), e.getMessage());
        return e;
    }

    // ---- global

    @Test
    void theListShowsEveryPluginAndWhereEachValueComesFrom() {
        Node n = node("a");
        Map<String, Object> list = n.api.list();
        JsonNode probe = plugin(list, "probe");
        assertTrue(probe.path("loaded").asBoolean() && probe.path("enabled").asBoolean() && probe.path("code").asBoolean());
        assertFalse(probe.path("restartRequired").asBoolean());
        assertEquals("Shows its settings.", probe.path("description").asText());
        assertEquals("file", field(probe, "greeting").path("origin").asText());
        assertEquals("file", field(probe, "greeting").path("effective").asText());
        assertFalse(field(probe, "greeting").has("value"));
        assertEquals("default", field(probe, "limit").path("origin").asText());
        assertEquals(5, field(probe, "limit").path("effective").asInt());
        assertEquals(1, field(probe, "limit").path("min").asInt());
        assertEquals("[\"GLOBAL\",\"ROLE\"]", field(probe, "limit").path("levels").toString());
        assertFalse(field(probe, "key").has("effective"));
        JsonNode mailer = plugin(list, "mailer");
        assertFalse(mailer.path("enabled").asBoolean() || mailer.path("loaded").asBoolean());
        assertEquals("oauth", mailer.path("connections").get(0).path("kind").asText());
        assertEquals("plugin:mailer:mail", mailer.path("connections").get(0).path("source").asText());
        assertFalse(mailer.path("connections").get(0).path("configured").asBoolean());
    }

    @Test
    void aStoredValueWinsFromTheNextCallAndAResetGoesBackToTheFile() {
        Node n = node("a");
        assertEquals("file", n.probe.of(ANN).path("greeting").asText());
        Map<String, Object> out = n.api.put("probe", settings("greeting", "stored", "tags", List.of("z")));
        assertEquals(false, out.get("restartRequired"));
        assertEquals("global", field(out, "greeting").path("origin").asText());
        assertEquals("stored", n.probe.of(ANN).path("greeting").asText());
        assertEquals("[\"z\"]", n.probe.of(ANN).path("tags").toString(), "a list is replaced whole");

        out = n.api.put("probe", settings("greeting", null));
        assertEquals("file", field(out, "greeting").path("origin").asText());
        assertFalse(field(out, "greeting").has("value"));
        assertEquals("file", n.probe.of(ANN).path("greeting").asText());
        assertEquals("[\"z\"]", n.probe.of(ANN).path("tags").toString(), "the other keys stay");
        n.api.put("probe", settings("tags", null));
        assertTrue(n.sink.get("plugins").isEmpty(), "nothing is left of a plugin with nothing stored");
    }

    @Test
    void theStartAndTheNextCallGiveOneAnswer() throws Exception {
        node("a").api.put("probe", settings("greeting", "${PATH}", "tags", List.of("z"), "folder", "b"));
        // the properties win over the file, the stored values over both
        Node n = new Node("b", Cluster.memory(), null, null, Map.of("probe",
                new JllmProperties.Plugin(null, Map.of("greeting", "property", "limit", 7))));
        assertEquals("${PATH}", n.probe.installed.path("greeting").asText(), "a stored value is not expanded");
        assertEquals("${PATH}", n.probe.of(ANN).path("greeting").asText());
        assertEquals("[\"z\"]", n.probe.installed.path("tags").toString());
        assertEquals(7, n.probe.installed.path("limit").asInt());
        assertEquals("b", n.probe.of(ANN).path("folder").asText());
        assertEquals("file", field(plugin(n.api.list(), "probe"), "limit").path("origin").asText());
        n.api.put("probe", settings("greeting", null));
        assertEquals("property", n.probe.of(ANN).path("greeting").asText());
    }

    @Test
    void theVariablesOfASettingsFileAreNotShownExpanded() throws Exception {
        config.settings = MAPPER.readTree("{\"plugins\":{\"probe\":{\"settings\":{\"greeting\":\"${PATH}\",\"key\":\"literal\"}}}}");
        Node n = node("a");
        assertEquals(System.getenv("PATH"), n.probe.of(ANN).path("greeting").asText());
        JsonNode probe = plugin(n.api.list(), "probe");
        assertEquals("${PATH}", field(probe, "greeting").path("effective").asText());
        assertEquals("***", field(probe, "key").path("effective").asText());
    }

    @Test
    void aRestartFieldAppliesAtTheNextStartAndTheAnswerSaysSo() {
        Node n = node("a");
        assertEquals(true, n.api.put("probe", settings("folder", "b")).get("restartRequired"));
        assertEquals("a", n.probe.of(ANN).path("folder").asText(), "the running plugin keeps the value it started with");
        assertTrue(plugin(n.api.list(), "probe").path("restartRequired").asBoolean());
        assertEquals(false, n.api.put("probe", settings("limit", 9)).get("restartRequired"), "not because of this change");
        Node next = node("b");
        assertEquals("b", next.probe.installed.path("folder").asText());
        assertFalse(plugin(next.api.list(), "probe").path("restartRequired").asBoolean());
        n.api.put("probe", settings("folder", null));
        assertFalse(plugin(n.api.list(), "probe").path("restartRequired").asBoolean(), "back to the value of the start");
    }

    @Test
    void theSwitchNeedsARestart() {
        Node n = node("a");
        assertEquals(true, n.api.put("probe", Map.of("enabled", false)).get("restartRequired"));
        assertEquals("file", n.probe.of(ANN).path("greeting").asText(), "still running");
        Node next = node("b");
        assertNull(next.probe.installed);
        assertFalse(plugin(next.api.list(), "probe").path("loaded").asBoolean());
        n.api.put("probe", Map.of("enabled", true));
        assertTrue(n.sink.get("plugins").isEmpty(), "back to what the files say");
    }

    @Test
    void aRefusedValueIsNotStored() {
        Node n = node("a");
        assertEquals("No bad greetings", refused(400, () -> n.api.put("probe", settings("greeting", "bad"))).getMessage());
        refused(400, () -> n.api.put("probe", settings("limit", 101)));
        refused(400, () -> n.api.put("probe", settings("limit", "3")));
        refused(400, () -> n.api.put("probe", settings("limit", 3, "nope", 1)));
        refused(400, () -> n.api.put("probe", Map.of("enabled", "yes")));
        refused(400, () -> n.api.put("probe", Map.of("other", 1)));
        refused(404, () -> n.api.put("nope", Map.of()));
        assertTrue(n.sink.sections().keySet().stream().noneMatch(s -> s.contains("plugins")));
    }

    @Test
    void aSecretIsAnAllowedVariableAndTheAnswerDoesNotSayWhetherItExists() {
        Node n = node("a");
        ApiException plain = refused(400, () -> n.api.put("probe", settings("key", "hunter2")));
        assertFalse(plain.getMessage().contains("hunter2"));
        String known = refused(400, () -> n.api.put("probe", settings("key", "env:PATH"))).getMessage();
        String unknown = refused(400, () -> n.api.put("probe", settings("key", "env:SURELY_NOT_SET_42"))).getMessage();
        assertEquals(known.replace("PATH", "X"), unknown.replace("SURELY_NOT_SET_42", "X"));
        assertTrue(n.sink.get("plugins").isEmpty());
        n.api.put("probe", settings("key", "env:MAIL_SECRET"));
        assertEquals("env:MAIL_SECRET", field(plugin(n.api.list(), "probe"), "key").path("value").asText());
    }

    @Test
    void anAdministratorsChangeIsAuditedWithoutItsValues() {
        Node n = node("a");
        List<String> audit = n.probe.audit;
        n.api.put("probe", settings("greeting", "confidential"));
        n.api.putRole("red", "probe", settings("greeting", "confidential"));
        n.api.putRoleOrder(Map.of("order", List.of("red")));
        assertEquals(3, audit.size(), audit.toString());
        assertTrue(audit.get(0).contains("plugin.settings") && audit.get(0).contains("greeting"), audit.toString());
        assertFalse(audit.toString().contains("confidential"));
    }

    @Test
    void theWebHostRunsScriptsUnderTheUntrustedPolicyUnlessSomethingNamesAnother() throws Exception {
        PluginValues values = node("a").harness.services().lookup(PluginValues.class).orElseThrow();
        assertEquals("untrusted", values.global("js").path("policy").asText());
        config.settings = MAPPER.readTree("{\"plugins\":{\"js\":{\"enabled\":true,\"settings\":{\"policy\":\"isolated\"}}}}");
        values = node("b").harness.services().lookup(PluginValues.class).orElseThrow();
        assertEquals("isolated", values.global("js").path("policy").asText());
    }

    // ---- connections

    @Test
    void aPluginWhoseLoginsCannotWorkIsNotEnabled() throws Exception {
        Map<String, Object> on = Map.of("enabled", true, "settings",
                Map.of("mailTokenUrl", "https://id.example/token", "mailAuthorizationUrl", "https://id.example/auth"));
        Node plain = node("a");
        String why = refused(400, () -> plain.api.put("mailer", on)).getMessage();
        assertTrue(why.contains("JLLM_TOKEN_KEY") && why.contains("Mail"), why);
        assertTrue(plain.sink.get("plugins").isEmpty());

        TokenStore encrypted = new FileTokenStore(dir.resolve("enc"), new TokenCipher(Base64.getDecoder().decode(TokenCipher.newKey()), null));
        Node noUrl = new Node("b", Cluster.memory(), encrypted, null, null);
        why = refused(400, () -> noUrl.api.put("mailer", on)).getMessage();
        assertTrue(why.contains("jllm.web.public-url"), why);
        // off: the values can be prepared, and the list says what is missing
        Map<String, Object> off = noUrl.api.put("mailer", Map.of("settings", on.get("settings")));
        assertTrue(String.valueOf(off.get("problem")).contains("jllm.web.public-url"), off.toString());

        Node ready = new Node("c", Cluster.memory(), encrypted, "https://jllm.example", null);
        Map<String, Object> out = ready.api.put("mailer", Map.of("enabled", true));
        assertEquals(true, out.get("restartRequired"));
        assertFalse(out.containsKey("problem"));
        assertEquals(true, MAPPER.valueToTree(out).path("connections").get(0).path("configured").asBoolean());
    }

    @Test
    void aSettingThatWouldStopTheNextStartIsRefusedWhileThePluginIsOn() {
        Node n = node("a");
        n.api.put("mailer", Map.of("enabled", true)); // nothing configured yet: no login to protect
        assertTrue(refused(400, () -> n.api.put("mailer", settings("mailIssuer", "https://id.example")))
                .getMessage().contains("JLLM_TOKEN_KEY"));
        n.api.put("mailer", Map.of("enabled", false, "settings", Map.of("mailIssuer", "https://id.example")));
    }

    // ---- roles

    @Test
    void aRoleValueAppliesToThatRoleOnlyAndTheOrderDecides() {
        Node n = node("a");
        n.api.putRole("red", "probe", settings("greeting", "from red", "limit", 10));
        assertEquals("from red", n.probe.of(ANN).path("greeting").asText());
        assertEquals("file", n.probe.of(BOB).path("greeting").asText());
        JsonNode view = plugin(n.api.role("red"), "probe");
        assertEquals("role", field(view, "greeting").path("origin").asText());
        assertEquals("red", field(view, "greeting").path("originRole").asText());
        assertEquals(2, view.path("fields").size(), "only the fields of the level");
        assertEquals("file", field(plugin(n.api.role("blue"), "probe"), "greeting").path("origin").asText());

        n.api.putRole("blue", "probe", settings("greeting", "from blue"));
        PluginValues values = n.harness.services().lookup(PluginValues.class).orElseThrow();
        Set<String> both = Set.of("red", "blue");
        assertEquals("from blue", last(values.overrides("probe", null, both)), "by name without an order");
        n.api.putRoleOrder(Map.of("order", List.of("red")));
        assertEquals("from red", last(values.overrides("probe", null, both)));
        assertEquals(Map.of("order", List.of("red")), n.api.roleOrder());
        refused(400, () -> n.api.putRoleOrder(Map.of("order", List.of("nobody"))));

        refused(400, () -> n.api.putRole("red", "probe", settings("folder", "x")));
        refused(404, () -> n.api.putRole("nobody", "probe", settings("limit", 1)));
        n.api.putRole("red", "probe", settings("greeting", null));
        assertEquals("file", n.probe.of(ANN).path("greeting").asText());
        assertEquals(10, n.probe.of(ANN).path("limit").asInt());
    }

    private static String last(List<PluginValues.Layer> layers) {
        return layers.get(layers.size() - 1).values().path("greeting").asText();
    }

    @Test
    void aDeletedRoleTakesItsValuesAndItsPlaceWithIt() {
        Node n = node("a");
        n.api.putRole("red", "probe", settings("limit", 10));
        n.api.putRoleOrder(Map.of("order", List.of("red", "blue")));
        permissions.delete("red");
        permissions.save(role("red"));
        assertEquals(5, n.probe.of(ANN).path("limit").asInt());
        assertEquals(Map.of("order", List.of("blue")), n.api.roleOrder());
    }

    // ---- users

    @Test
    void aUserValueAppliesToThatUserOnlyAndOnlyToTheirFields() {
        Node n = node("a");
        n.api.putRole("red", "probe", settings("greeting", "from red"));
        Map<String, Object> out = n.api.putMine("probe", settings("greeting", "mine"), ANN);
        assertEquals("user", field(out, "greeting").path("origin").asText());
        assertEquals(2, ((List<?>) out.get("fields")).size());
        assertEquals("mine", n.probe.of(ANN).path("greeting").asText());
        assertEquals("file", n.probe.of(BOB).path("greeting").asText());
        assertEquals("from red", n.probe.of(new User("cat", "Cat", "red", null)).path("greeting").asText());

        for (String key : List.of("limit", "tags", "folder", "key")) {
            refused(400, () -> n.api.putMine("probe", settings(key, "limit".equals(key) ? 99 : "x"), ANN));
        }
        refused(400, () -> n.api.putMine("probe", settings("greeting", "bad"), ANN));
        refused(401, () -> n.api.putMine("probe", settings("greeting", "x"), null));
        refused(404, () -> n.api.putMine("mailer", Map.of(), ANN));
        assertEquals("mine", n.probe.of(ANN).path("greeting").asText());

        JsonNode reset = field(n.api.putMine("probe", settings("greeting", null), ANN), "greeting");
        assertEquals("role", reset.path("origin").asText());
        assertEquals("red", reset.path("originRole").asText());
    }

    @Test
    void aLockedFieldIgnoresTheUsersUntilItIsUnlocked() {
        Node n = node("a");
        n.api.putMine("probe", settings("greeting", "mine"), ANN);
        refused(400, () -> n.api.put("probe", Map.of("locked", Map.of("limit", true))));
        refused(400, () -> n.api.put("probe", Map.of("locked", Map.of("greeting", "yes"))));
        Map<String, Object> out = n.api.put("probe", Map.of("locked", Map.of("greeting", true)));
        assertEquals(false, out.get("restartRequired"));
        assertTrue(field(out, "greeting").path("locked").asBoolean());
        assertFalse(field(out, "limit").has("locked"));

        assertEquals("file", n.probe.of(ANN).path("greeting").asText());
        JsonNode mine = field(plugin(n.api.mine(ANN), "probe"), "greeting");
        assertTrue(mine.path("locked").asBoolean());
        assertFalse(mine.has("value"));
        assertEquals("file", mine.path("origin").asText());
        ApiException e = refused(403, () -> n.api.putMine("probe", settings("greeting", "again"), ANN));
        assertTrue(e.getMessage().contains("greeting"), e.getMessage());

        n.api.put("probe", Map.of("locked", Map.of("greeting", false)));
        assertEquals("mine", n.probe.of(ANN).path("greeting").asText(), "the value was kept");
        assertTrue(n.sink.get(StoredPluginValues.HOST_SECTION).isEmpty());

        // a field only the users set is listed for its lock, not for a value
        assertFalse(field(plugin(n.api.list(), "probe"), "nickname").path("locked").asBoolean(true));
        refused(400, () -> n.api.put("probe", settings("nickname", "x")));
        assertTrue(field(n.api.put("probe", Map.of("locked", Map.of("nickname", true))), "nickname").path("locked").asBoolean());
        refused(403, () -> n.api.putMine("probe", settings("nickname", "x"), ANN));

        n.api.put("probe", Map.of("locked", Map.of("greeting", true)));
        n.api.putMine("probe", settings("greeting", null), ANN); // a reset is allowed
        n.api.put("probe", Map.of("locked", Map.of("greeting", false)));
        assertEquals("file", n.probe.of(ANN).path("greeting").asText());
    }

    @Test
    void theUsersValuesGoWithTheUserAndAreOutOfThePluginsReach() {
        Node n = node("a");
        n.api.putMine("probe", settings("greeting", "mine"), ANN);
        n.api.putMine("probe", settings("greeting", "other"), BOB);
        PluginStorages storages = n.harness.services().lookup(PluginStorages.class).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> storages.forPlugin(StoredPluginValues.AREA));
        assertFalse(org.kendar.llm.harness.plugin.JllmPlugin.ID_PATTERN.matcher(StoredPluginValues.AREA).matches());
        assertEquals("mine", storages.documentsOf("ann").get(0).doc().path("greeting").asText(), "in the export");
        storages.deleteOwner("ann");
        assertEquals("file", n.probe.of(ANN).path("greeting").asText());
        assertEquals("other", n.probe.of(BOB).path("greeting").asText());
    }

    // ---- several nodes

    @Test
    void aChangeOnOneNodeAppliesOnTheOther() {
        SharedTestBackend shared = new SharedTestBackend();
        Cluster ca = shared.node("a");
        Cluster cb = shared.node("b");
        Node a = new Node("a", ca, null, null, null);
        Node b = new Node("b", cb, null, null, null);
        try (var x = ClusterSettings.bind(a.sink, ca); var y = ClusterSettings.bind(b.sink, cb)) {
            a.api.put("probe", settings("greeting", "from a"));
            assertEquals("from a", b.probe.of(ANN).path("greeting").asText());
            b.api.put("probe", settings("limit", 8));
            assertEquals("from a", a.probe.of(ANN).path("greeting").asText(), "a change keeps the other node's");
            assertEquals(8, a.probe.of(ANN).path("limit").asInt());
            a.api.putRole("red", "probe", settings("greeting", "red"));
            assertEquals("red", b.probe.of(ANN).path("greeting").asText());
            a.api.putMine("probe", settings("greeting", "mine"), ANN);
            assertEquals("mine", b.probe.of(ANN).path("greeting").asText());
            b.api.put("probe", Map.of("locked", Map.of("greeting", true)));
            assertEquals("red", a.probe.of(ANN).path("greeting").asText());
            a.api.put("probe", settings("folder", "b"));
            assertTrue(plugin(b.api.list(), "probe").path("restartRequired").asBoolean());
        }
    }
}
