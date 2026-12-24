package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.commands.CustomCommand;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.plugin.MemoryPluginStorage;
import org.kendar.llm.harness.plugin.PluginMerge;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.tools.DocumentReader;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.workflows.WorkflowApi;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class WorkflowsPluginTest {
    /** Collects what a plugin contributes. */
    static final class Recorder implements PluginRegistrar {
        final Map<String, CustomCommand> commands = new LinkedHashMap<>();
        final java.util.List<HarnessTool> tools = new java.util.ArrayList<>();
        final ServiceRegistry services = new ServiceRegistry();
        final JsonNode installed;

        final MemoryPluginStorage storage = new MemoryPluginStorage();

        Recorder(JsonNode installed) {
            this.installed = installed;
            services.publish(PluginStorages.class, id -> storage);
        }

        public PluginRegistrar tool(HarnessTool t) {
            tools.add(t);
            return this;
        }

        public PluginRegistrar hook(HookEvent e, Hook h) {
            return this;
        }

        public PluginRegistrar command(String n, String d, CustomCommand c) {
            commands.put(n, c);
            return this;
        }

        public PluginRegistrar documentReader(DocumentReader r) {
            return this;
        }

        public PluginRegistrar replaces(String t) {
            return this;
        }

        public PluginRegistrar toolNameCheck(Consumer<Collection<String>> c) {
            return this;
        }

        public org.kendar.llm.harness.plugin.PluginSettings pluginSettings() {
            return new org.kendar.llm.harness.plugin.PluginServices(WorkflowsPlugin.ID, new WorkflowsPlugin().describe(),
                    installed, services);
        }

        public org.kendar.llm.harness.plugin.PluginConnections connections() {
            return null;
        }

        public ServiceRegistry services() {
            return services;
        }

        public org.kendar.llm.harness.tools.ToolCatalog catalog() {
            return null;
        }
    }

    private static JsonNode j(String s) {
        return Json.parse(s.replace('\'', '"'));
    }

    private JsonNode settings() {
        return j("{'chatUser':'ann'}");
    }

    @Test
    void installsCommandsAndServiceButNoTools() throws Exception {
        Recorder r = new Recorder(settings());
        new WorkflowsPlugin().install(r, settings());
        assertTrue(r.tools.isEmpty(), "flows are never tools");
        assertEquals(Set.of("/flows", "/flow-start", "/flow-resume", "/flow-request", "/flow-cancel"), r.commands.keySet());
        WorkflowApi api = r.services.lookup(WorkflowApi.class).orElseThrow();

        api.save("ann", Set.of(), "personal", j("""
                {'name':'ask','start':'q','steps':{
                 'q':{'type':'ask','kind':'text','text':'Name?','next':'end'},
                 'end':{'type':'finish','result':{'n':'{{steps.q}}'}}}}"""));
        assertTrue(r.commands.get("/flows").run("c", "", java.util.List.of()).contains("personal/ask"));
        String started = r.commands.get("/flow-start").run("c", "ask", java.util.List.of());
        assertTrue(started.contains("waiting") && started.contains("Name?"), started);
        String runId = started.substring(4, started.indexOf(':'));
        String done = r.commands.get("/flow-resume").run("c", runId + " Bob", java.util.List.of());
        assertTrue(done.contains("completed") && done.contains("Bob"), done);
        assertTrue(r.commands.get("/flow-resume").run("c", "", java.util.List.of()).startsWith("Usage"));
        api.save("ann", Set.of(), "personal", j("""
                {'name':'echo','start':'end','steps':{'end':{'type':'finish','result':{'c':'{{input.chat}}'}}}}"""));
        var hist = java.util.List.of(new org.kendar.llm.harness.commands.CustomCommand.ChatLine("user", "hello there"));
        assertTrue(r.commands.get("/flow-start").run("c", "--chat echo", hist).contains("hello there"));
        assertTrue(r.commands.get("/flow-start").run("c", "echo", hist).contains("no value"), "chat only on request");
    }

    @Test
    void keepsTheFlowsInThePluginStorageOfTheHost() {
        Recorder r = new Recorder(settings());
        new WorkflowsPlugin().install(r, settings());
        WorkflowApi api = r.services.lookup(WorkflowApi.class).orElseThrow();
        api.save("ann", Set.of(), "personal", j("{'name':'x','start':'e','steps':{'e':{'type':'finish'}}}"));
        assertEquals(java.util.List.of("x"), r.storage.ids("ann", "flows"));
    }

    @Test
    void secondPluginInstanceIsRefusedAsDuplicateService() {
        Recorder r = new Recorder(settings());
        new WorkflowsPlugin().install(r, settings());
        assertThrows(IllegalStateException.class, () -> new WorkflowsPlugin().install(r, settings()));
    }

    @Test
    void everySettingIsDeclaredWithTheDefaultOfTheCode() {
        var d = new WorkflowsPlugin().describe();
        assertEquals(Set.of("adminRole", "chatUser", "chatRoles", "commandRoles", "taskTimeoutSeconds"),
                d.fields().stream().map(SettingField::key).collect(java.util.stream.Collectors.toSet()));
        assertEquals(WorkflowsPlugin.Settings.from(null),
                WorkflowsPlugin.Settings.from(PluginMerge.merge(d, null, java.util.List.of())));
        assertTrue(d.fields().stream().noneMatch(SettingField::restart), "all are read at each use");
    }

    @Test
    void aChangedSettingAppliesFromTheNextCall() throws Exception {
        Recorder r = new Recorder(settings());
        var now = new java.util.concurrent.atomic.AtomicReference<>(settings());
        r.services.publish(org.kendar.llm.harness.plugin.PluginValues.class, new org.kendar.llm.harness.plugin.PluginValues() {
            @Override
            public JsonNode global(String pluginId) {
                return now.get();
            }

            @Override
            public java.util.List<Layer> overrides(String pluginId, String user, Set<String> roles) {
                return java.util.List.of();
            }
        });
        new WorkflowsPlugin().install(r, settings());
        WorkflowApi api = r.services.lookup(WorkflowApi.class).orElseThrow();
        JsonNode flow = j("{'name':'x','start':'e','steps':{'e':{'type':'finish'}}}");
        api.save("bob", Set.of(), "personal", flow);
        assertEquals("No flows.", r.commands.get("/flows").run("c", "", java.util.List.of()));
        assertThrows(FlowException.class, () -> api.save("bob", Set.of("boss"), "global", flow));

        now.set(j("{'chatUser':'bob','adminRole':'boss'}"));
        assertTrue(r.commands.get("/flows").run("c", "", java.util.List.of()).contains("personal/x"));
        api.save("bob", Set.of("boss"), "global", flow);
        assertThrows(FlowException.class, () -> api.save("ann", Set.of("admin"), "global", flow), "no longer the role");
    }

    @Test
    void theSettingsCheckRefusesATimeoutThatIsNotPositive() {
        WorkflowsPlugin p = new WorkflowsPlugin();
        p.validateSettings(j("{'taskTimeoutSeconds':0.5}"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> p.validateSettings(j("{'taskTimeoutSeconds':0}")))
                .getMessage().contains("taskTimeoutSeconds"));
    }

    @Test
    void theToolsSwitchedOffPerFlowAreKeptBesideTheFlows() {
        MemoryPluginStorage mem = new MemoryPluginStorage();
        var s = new PluginStores.Switches(mem);
        s.setDisabled("ann", "personal/a", java.util.List.of("bash", "grep"));
        s.setDisabled("bob", "personal/a", java.util.List.of("bash"));
        assertEquals(java.util.List.of("bash", "grep"), new PluginStores.Switches(mem).disabled("ann", "personal/a"));
        s.forget("ann", "personal/a");
        assertTrue(s.disabled("ann", "personal/a").isEmpty());
        assertEquals(java.util.List.of("bash"), s.disabled("bob", "personal/a"));
        s.forget(null, "personal/a");
        assertTrue(s.disabled("bob", "personal/a").isEmpty());
        assertTrue(mem.owners("tool-switches").isEmpty(), "nothing is left");
    }
}
