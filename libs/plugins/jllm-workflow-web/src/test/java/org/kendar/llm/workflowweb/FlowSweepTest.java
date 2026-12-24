package org.kendar.llm.workflowweb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.commands.CustomCommand;
import org.kendar.llm.harness.hooks.Hook;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.plugin.MemoryPluginStorage;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.WebPluginHost;
import org.kendar.llm.harness.tools.DocumentReader;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.workflows.WorkflowApi;
import org.kendar.llm.workflows.WorkflowsPlugin;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** The sweep of the web plugin: overdue waits end and runs left by a stopped process go on, without any request. */
class FlowSweepTest {
    private static final ObjectMapper M = new ObjectMapper();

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
            return null;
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

    private static final String WAITS = """
            {'name':'waits','start':'q','steps':{
              'q':{'type':'ask','kind':'text','text':'?','waitMs':50,'onTimeout':'late','next':'end'},
              'late':{'type':'finish','result':{'r':'timeout'}},
              'end':{'type':'finish','result':{'r':'{{steps.q}}'}}}}""";

    private record Setup(WorkflowApi api, MemoryPluginStorage mem, Rec rec) {
    }

    private Setup engine() throws Exception {
        Rec rec = new Rec();
        MemoryPluginStorage mem = new MemoryPluginStorage();
        rec.services.publish(PluginStorages.class, id -> mem);
        new WorkflowsPlugin().install(rec, j("{'dir':'" + Path.of(System.getProperty("java.io.tmpdir"))
                .toString().replace("\\", "/") + "'}"));
        WorkflowApi api = rec.services.lookup(WorkflowApi.class).orElseThrow();
        api.save("ann", Set.of(), "personal", j(WAITS));
        return new Setup(api, mem, rec);
    }

    private WebPluginHost host(Setup s, double sweepSeconds) throws Exception {
        WebPluginHost h = new WebPluginHost(s.rec().services, id -> s.mem(),
                j("{'jllm-workflow-web':{'enabled':true,'settings':{'sweepSeconds':" + sweepSeconds + "}}}"));
        h.load(List.of(new WorkflowWebPlugin()));
        assertEquals(List.of(WorkflowWebPlugin.ID), h.loaded(), h.warnings().toString());
        return h;
    }

    private JsonNode until(WorkflowApi api, String runId, String status) throws InterruptedException {
        JsonNode run = null;
        for (int i = 0; i < 400; i++) {
            run = api.run("ann", Set.of(), runId);
            if (status.equals(run.path("status").asText())) return run;
            Thread.sleep(25);
        }
        throw new AssertionError("run " + runId + " is " + run);
    }

    @Test
    void anOverdueWaitEndsWithoutAnyRequest() throws Exception {
        Setup s = engine();
        String id = s.api().start("ann", Set.of(), "waits", "personal", j("{}"), null).path("runId").asText();
        assertEquals("waiting", s.api().run("ann", Set.of(), id).path("status").asText());
        WebPluginHost h = host(s, 0.05);
        List<String> events = new ArrayList<>();
        h.events(WorkflowWebPlugin.ID).subscribe("ann", e -> events.add(e.type() + ":" + e.data()));
        try {
            JsonNode run = until(s.api(), id, "completed");
            assertEquals("timeout", run.path("result").path("r").asText());
            for (int i = 0; i < 100 && events.stream().noneMatch(e -> e.contains("completed")); i++) Thread.sleep(20);
            assertTrue(events.stream().anyMatch(e -> e.contains("completed")), events.toString());
        } finally {
            h.close();
        }
    }

    @Test
    void aRunLeftRunningByAStoppedProcessGoesOnAtStart() throws Exception {
        Setup s = engine();
        String id = s.api().start("ann", Set.of(), "waits", "personal", j("{}"), null).path("runId").asText();
        // the answer was recorded, then the process stopped before walking the run
        s.api().prepareAnswer("ann", Set.of(), id, j("'hello'"));
        assertEquals("running", s.api().run("ann", Set.of(), id).path("status").asText());
        WebPluginHost h = host(s, 3600); // only the sweep at the start runs in this test
        try {
            JsonNode run = until(s.api(), id, "completed");
            assertEquals("hello", run.path("result").path("r").asText());
        } finally {
            h.close();
        }
    }

    @Test
    void closeStopsTheSweep() throws Exception {
        Setup s = engine();
        WebPluginHost h = host(s, 0.05);
        h.close();
        String id = s.api().start("ann", Set.of(), "waits", "personal", j("{}"), null).path("runId").asText();
        Thread.sleep(400); // several periods
        assertEquals("waiting", s.api().run("ann", Set.of(), id).path("status").asText());
    }

    @Test
    void sweepPeriodMustBePositive() throws Exception {
        Setup s = engine();
        WebPluginHost h = new WebPluginHost(s.rec().services, id -> s.mem(),
                j("{'jllm-workflow-web':{'enabled':true,'settings':{'sweepSeconds':0}}}"));
        h.load(List.of(new WorkflowWebPlugin()));
        assertTrue(h.loaded().isEmpty());
        assertTrue(h.warnings().toString().contains("sweepSeconds"), h.warnings().toString());
    }

    @Test
    void theSweepPeriodIsDeclaredWithTheDefaultOfTheCodeAndChecked() throws Exception {
        WorkflowWebPlugin p = new WorkflowWebPlugin();
        var fields = p.describe().fields();
        assertEquals(List.of("sweepSeconds"), fields.stream().map(SettingField::key).toList());
        assertTrue(fields.get(0).restart());
        assertEquals(WorkflowWebPlugin.DEFAULT_SWEEP.toSeconds(), fields.get(0).defaultValue().asLong());
        assertEquals(WorkflowWebPlugin.DEFAULT_SWEEP, WorkflowWebPlugin.sweepPeriod(null));
        p.validateSettings(j("{'sweepSeconds':0.5}"));
        assertThrows(IllegalArgumentException.class, () -> p.validateSettings(j("{'sweepSeconds':0}")));
    }
}
