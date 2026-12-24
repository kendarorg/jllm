package org.kendar.llm.workflowweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.commands.CustomCommand;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.plugin.MemoryPluginStorage;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.WebPluginHost;
import org.kendar.llm.harness.plugin.WebRequest;
import org.kendar.llm.harness.plugin.WebResponse;
import org.kendar.llm.harness.tools.DocumentReader;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.workflows.FlowToolSwitchService;
import org.kendar.llm.workflows.WorkflowsPlugin;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** The tool limit through the endpoints: the limit is admin-only, the user's switches are the user's own. */
class FlowToolsEndpointsTest {
    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path dir;

    private static JsonNode j(String s) throws Exception {
        return M.readTree(s.replace('\'', '"'));
    }

    private static final class Rec implements PluginRegistrar {
        final ServiceRegistry services = new ServiceRegistry();

        public PluginRegistrar tool(HarnessTool t) {
            return this;
        }

        public PluginRegistrar hook(HookEvent e, Hook h) {
            return this;
        }

        public PluginRegistrar command(String n, String d, CustomCommand c) {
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
                    com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode(), services);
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

    private final FlowToolSwitchService switches = new FlowToolSwitchService.Memory();

    private WebPluginHost host() throws Exception {
        Rec rec = new Rec();
        MemoryPluginStorage mem = new MemoryPluginStorage();
        rec.services.publish(PluginStorages.class, id -> mem);
        rec.services.publish(FlowToolSwitchService.class, switches);
        new WorkflowsPlugin().install(rec, j("{}"));
        WebPluginHost h = new WebPluginHost(rec.services, id -> mem, j("{'jllm-workflow-web':{'enabled':true}}"));
        h.load(List.of(new WorkflowWebPlugin()));
        return h;
    }

    private WebResponse call(WebPluginHost h, String method, String path, String user, boolean admin, String body)
            throws Exception {
        return h.dispatch(WorkflowWebPlugin.ID, new WebRequest(method, path, Map.of(), Map.of(),
                body == null ? null : j(body), user, admin, admin ? Set.of("admin") : Set.of("user")));
    }

    private static String flow(String name, String scope, String extra) {
        return "{'name':'" + name + "','scope':'" + scope + "'," + extra + "'start':'e','steps':{'e':{'type':'finish'}}}";
    }

    @Test
    void theLimitIsWrittenByAnAdministratorOnlyAndShownToEveryone() throws Exception {
        WebPluginHost h = host();
        assertEquals(200, call(h, "PUT", "/flows/global", "root", true, flow("shared", "global", "'allowedTools':['read_*'],")).status());
        assertEquals(403, call(h, "PUT", "/flows/personal", "ann", false, flow("mine", "personal", "'allowedTools':['read_*'],")).status());
        assertEquals(200, call(h, "PUT", "/flows/personal", "ann", false, flow("mine", "personal", "")).status());
        assertEquals(403, call(h, "PUT", "/flows/personal", "ann", false, flow("mine", "personal", "'allowedTools':[],")).status(),
                "adding a limit to an existing flow is refused too");
        JsonNode v = call(h, "POST", "/flows/validate", "ann", false,
                "{'scope':'personal','flow':" + flow("mine", "personal", "'allowedTools':['x'],") + "}").body();
        assertTrue(v.path("errors").toString().contains("Only administrators"), v.toString());

        JsonNode s = call(h, "GET", "/flows/global/shared/tools", "ann", false, null).body();
        assertEquals("read_*", s.path("allowedTools").get(0).asText());
        assertFalse(s.path("canEditAllowed").asBoolean());
        assertTrue(call(h, "GET", "/flows/global/shared/tools", "root", true, null).body().path("canEditAllowed").asBoolean());
        assertTrue(call(h, "GET", "/flows/personal/mine/tools", "ann", false, null).body().path("allowedTools").isNull());
    }

    @Test
    void aUserSwitchesToolsOffForThemselvesOnlyAndNeverTouchesTheLimit() throws Exception {
        WebPluginHost h = host();
        call(h, "PUT", "/flows/global", "root", true, flow("shared", "global", "'allowedTools':['read_*','grep'],"));
        JsonNode r = call(h, "PUT", "/flows/global/shared/tools", "ann", false,
                "{'disabledTools':['grep','google_*'],'allowedTools':[]}").body();
        assertEquals(2, r.path("disabledTools").size());
        assertEquals(2, r.path("allowedTools").size(), "the limit is not part of what the user can write");
        assertEquals(List.of("grep", "google_*"), switches.disabled("ann", "global/shared"));
        assertEquals(List.of(), switches.disabled("root", "global/shared"));
        assertEquals(0, call(h, "GET", "/flows/global/shared/tools", "bob", false, null).body().path("disabledTools").size());
        assertEquals(400, call(h, "PUT", "/flows/global/shared/tools", "ann", false, "{'disabledTools':'grep'}").status());
        assertEquals(400, call(h, "PUT", "/flows/global/shared/tools", "ann", false, "{'disabledTools':[1]}").status());
        assertEquals(400, call(h, "PUT", "/flows/global/shared/tools", "ann", false,
                "{'disabledTools':['" + "x".repeat(300) + "']}").status());
        assertEquals(403, call(h, "PUT", "/flows/global/nothing/tools", "ann", false, "{'disabledTools':[]}").status());
        assertEquals(List.of("grep", "google_*"), switches.disabled("ann", "global/shared"), "a refused write changes nothing");
    }

    @Test
    void deletingAFlowDropsEveryonesSwitches() throws Exception {
        WebPluginHost h = host();
        call(h, "PUT", "/flows/global", "root", true, flow("shared", "global", ""));
        call(h, "PUT", "/flows/global/shared/tools", "ann", false, "{'disabledTools':['grep']}");
        call(h, "PUT", "/flows/global/shared/tools", "bob", false, "{'disabledTools':['bash']}");
        assertEquals(200, call(h, "DELETE", "/flows/global/shared", "root", true, null).status());
        assertEquals(List.of(), switches.disabled("ann", "global/shared"));
        assertEquals(List.of(), switches.disabled("bob", "global/shared"));
    }

    @Test
    void catalogueTasksHaveTheSameLimitAndSwitches() throws Exception {
        WebPluginHost h = host();
        String t = "{'name':'greet','version':1,'agent':'a','prompt':'hi','answer':'text','allowedTools':['read_*']}";
        assertEquals(403, call(h, "PUT", "/tasks/personal", "ann", false, t).status());
        assertEquals(200, call(h, "PUT", "/tasks/global", "root", true, t).status());
        assertEquals(200, call(h, "PUT", "/tasks/global/greet/tools", "ann", false, "{'disabledTools':['read_x']}").status());
        JsonNode s = call(h, "GET", "/tasks/global/greet/tools", "ann", false, null).body();
        assertEquals("read_*", s.path("allowedTools").get(0).asText());
        assertEquals("read_x", s.path("disabledTools").get(0).asText());
        assertEquals(List.of("read_x"), switches.disabled("ann", "global/task:greet"));
    }
}
