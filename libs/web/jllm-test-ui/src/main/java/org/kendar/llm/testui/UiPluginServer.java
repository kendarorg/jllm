package org.kendar.llm.testui;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.plugin.JllmPlugin;
import org.kendar.llm.harness.plugin.MemoryPluginStorage;
import org.kendar.llm.harness.plugin.PluginCatalog;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.settings.AbstractSettingsSink;
import org.kendar.llm.harness.settings.AgentRepository;
import org.kendar.llm.harness.settings.EnvReferences;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.harness.settings.SettingsSource;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.JllmProperties;
import org.kendar.llm.web.commons.LoginRequirements;
import org.kendar.llm.web.commons.plugins.PluginSettingsApi;
import org.kendar.llm.web.commons.plugins.StoredPluginValues;
import org.kendar.llm.web.commons.users.Permissions;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The server behind the settings forms of one plugin: the requests are answered by the {@link PluginSettingsApi} of the
 * web application, with everything stored in memory. The plugin counts as loaded, but it is never installed: only its
 * {@code describe} and {@code validateSettings} are called.
 */
final class UiPluginServer implements UiBackend {

    private static final ObjectMapper JSON = new ObjectMapper();
    static final String PLUGINS = "/api/admin/plugins";
    static final String ROLE = "dev";
    static final String ROLE_PLUGINS = "/api/admin/roles/" + ROLE + "/plugins";

    private final UiStub requests = new UiStub();
    private final String id;
    private final AgentHarness harness;
    private final Permissions permissions = new Permissions(new Roles());
    private final PluginSettingsApi api;

    UiPluginServer(JllmPlugin plugin) {
        id = plugin.id();
        ServiceRegistry services = new ServiceRegistry();
        Sink sink = new Sink();
        MemoryPluginStorage storage = new MemoryPluginStorage();
        ObjectNode files = JSON.createObjectNode();
        files.putObject(id).put("enabled", true);
        services.publish(StoredPluginValues.class, new StoredPluginValues(files, files, sink, name -> storage, services));
        harness = new AgentHarnessBuilder().services(services).withoutStandardTools().noProviderMessage("no model")
                .config(HarnessConfig.defaults().withSandboxBaseDir(Path.of("target", "test-ui").toString())).build();
        PluginCatalog catalog = PluginCatalog.of(services);
        catalog.add(plugin, "classpath");
        catalog.loaded(id);
        permissions.save(new Role(ROLE, List.of("*"), false, "ask", false, Map.of(), Map.of()));
        JllmProperties none = new JllmProperties(null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        api = new PluginSettingsApi(new Config(), sink, harness, permissions, Cluster.memory(), LoginRequirements.of(harness, none));
    }

    /** The plugin as the form of the level gets it. */
    JsonNode plugin(Level level) {
        return JSON.valueToTree(level == Level.GLOBAL ? api.list() : api.role(ROLE)).path("plugins").path(0);
    }

    /** The bodies sent to change the plugin at that level, oldest first. */
    JsonNode sent(Level level) {
        return requests.sent("PUT", (level == Level.GLOBAL ? PLUGINS : ROLE_PLUGINS) + "/" + id);
    }

    @Override
    public String origin() {
        return requests.origin();
    }

    @Override
    public void fetch(Request request, Answer answer) {
        try {
            Object body = call(request.method() + " " + request.path(), request.body());
            if (body != null) requests.answer(request.method(), request.path(), 200, JSON.writeValueAsString(body));
        } catch (ApiException e) { // as the web application answers it
            requests.answer(request.method(), request.path(), e.status(),
                    JSON.createObjectNode().put("error", e.getMessage()).toString());
        } catch (JsonProcessingException e) {
            throw new AssertionError(e);
        }
        requests.fetch(request, answer);
    }

    /** The answer; null when the forms have no use for the path. */
    private Object call(String request, String body) throws JsonProcessingException {
        if (request.equals("GET " + PLUGINS)) return api.list();
        if (request.equals("GET " + PLUGINS + "/_role-order")) return api.roleOrder();
        if (request.equals("PUT " + PLUGINS + "/" + id)) return api.put(id, map(body));
        if (request.equals("GET " + ROLE_PLUGINS)) return api.role(ROLE);
        if (request.equals("PUT " + ROLE_PLUGINS + "/" + id)) return api.putRole(ROLE, id, map(body));
        // the names are all the page reads of a role
        if (request.equals("GET /api/admin/roles")) return permissions.roles().stream().map(r -> Map.of("name", r.name())).toList();
        return null;
    }

    private static Map<String, Object> map(String body) throws JsonProcessingException {
        return JSON.readValue(body, new TypeReference<>() {
        });
    }

    @Override
    public Runnable events(String path, Events events) {
        return requests.events(path, events);
    }

    @Override
    public void close() {
        harness.close();
    }

    // ---- stores in memory

    private static final class Sink extends AbstractSettingsSink {
        private final Map<String, JsonNode> sections = new TreeMap<>();

        @Override
        protected Map<String, JsonNode> read() {
            return sections;
        }

        @Override
        protected boolean write(String section, JsonNode value) {
            return (value == null ? sections.remove(section) : sections.put(section, value)) != null;
        }

        @Override
        public String origin() {
            return "memory";
        }
    }

    private static final class Roles implements RoleRepository {
        private final Map<String, Role> roles = new TreeMap<>();

        @Override
        public Optional<Role> find(String name) {
            return Optional.ofNullable(roles.get(name));
        }

        @Override
        public List<Role> all() {
            return List.copyOf(roles.values());
        }

        @Override
        public void save(Role role) {
            roles.put(role.name(), role);
        }

        @Override
        public boolean delete(String name) {
            return roles.remove(name) != null;
        }
    }

    /** Only the variables a secret may name are asked for. */
    private static final class Config implements VirtualConfigProvider {
        @Override
        public List<String> envAllow() {
            return EnvReferences.DEFAULT_ALLOW;
        }

        @Override
        public void envAllow(List<String> patterns) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void storeSettings(JsonNode tree) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JsonNode settingsDocument() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Path> serverPaths() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String describe() {
            return "memory";
        }

        @Override
        public SettingsSource settings() {
            throw new UnsupportedOperationException();
        }

        @Override
        public InstructionRepository instructions() {
            throw new UnsupportedOperationException();
        }

        @Override
        public AgentRepository agents() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SkillRepository skills() {
            throw new UnsupportedOperationException();
        }

        @Override
        public PluginStorages pluginStorages() {
            throw new UnsupportedOperationException();
        }
    }
}
