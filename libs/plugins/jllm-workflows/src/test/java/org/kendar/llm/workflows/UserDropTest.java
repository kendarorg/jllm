package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.UserLifecycle;
import org.kendar.llm.harness.plugin.MemoryPluginStorage;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.plugin.ServiceRegistry;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** A deleted user leaves no run behind: active runs are cancelled, every run is removed, other users keep theirs. */
class UserDropTest {

    @TempDir
    Path dir;

    private static final String ASKING = """
            {'name':'ask','start':'q','steps':{
             'q':{'type':'ask','kind':'single','text':'Pick','options':{'a':'Alpha','b':'Beta'},'next':'e'},
             'e':{'type':'finish','result':{'picked':'{{steps.q}}'}}}}""";
    private static final String SIMPLE = "{'name':'done','start':'e','steps':{'e':{'type':'finish','result':{'r':'x'}}}}";

    private Workflows wf(RunStore runs) {
        Map<String, Set<String>> roles = Map.of("root", Set.of("admin"), "ann", Set.of("user"), "bob", Set.of("user"));
        var w = new Workflows(new Registry(), runs, new FlowStore.Files(dir.resolve("flows")),
                new TaskStore.Files(dir.resolve("tasks")), u -> roles.getOrDefault(u, Set.of()), "admin", null);
        w.save("root", FlowLibrary.GLOBAL, FlowDef.parse(ASKING.replace('\'', '"')));
        w.save("root", FlowLibrary.GLOBAL, FlowDef.parse(SIMPLE.replace('\'', '"')));
        return w;
    }

    private void checkDrop(RunStore runs) {
        Workflows w = wf(runs);
        var waiting = w.start("ann", "ask", null, null);
        var finished = w.start("ann", "done", null, null);
        var others = w.start("bob", "ask", null, null);
        assertEquals(FlowEngine.Status.WAITING, waiting.status());
        assertEquals(2, w.runs("ann").size());

        w.dropUser("ann");

        assertTrue(runs.list("ann").isEmpty());
        assertTrue(runs.load(waiting.runId()).isEmpty());
        assertTrue(runs.load(finished.runId()).isEmpty());
        assertEquals(RunRecord.WAITING, runs.load(others.runId()).orElseThrow().status, "another user keeps their run");
        w.dropUser("ann"); // idempotent
        assertThrows(IllegalArgumentException.class, () -> w.dropUser(" "));
    }

    @Test
    void memoryStore() {
        checkDrop(new RunStore.Memory());
    }

    @Test
    void fileStore() {
        checkDrop(new RunStore.Files(dir.resolve("runs")));
    }

    @Test
    void pluginStorageStore() {
        checkDrop(new PluginStores.Runs(new MemoryPluginStorage()));
    }

    @Test
    void theStepOfTheUserLifecycleRemovesTheRuns() throws Exception {
        ServiceRegistry services = new ServiceRegistry();
        UserLifecycle lifecycle = new UserLifecycle();
        services.publish(UserLifecycle.class, lifecycle);
        MemoryPluginStorage mem = new MemoryPluginStorage();
        services.publish(PluginStorages.class, id -> mem);
        new WorkflowsPlugin().install(registrar(services), new ObjectMapper().readTree(
                "{\"dir\":\"" + dir.toString().replace("\\", "/") + "\"}"));
        assertTrue(lifecycle.steps().contains("flow-runs"));

        var runs = new PluginStores.Runs(mem);
        var rec = new RunRecord("run-1", "ann", FlowDef.parse(SIMPLE.replace('\'', '"')).doc(),
                new ObjectMapper().createObjectNode());
        rec.status = RunRecord.WAITING;
        runs.save(rec);
        assertTrue(lifecycle.drop("ann").complete());
        assertTrue(runs.list("ann").isEmpty());
    }

    private static PluginRegistrar registrar(ServiceRegistry services) {
        return (PluginRegistrar) java.lang.reflect.Proxy.newProxyInstance(PluginRegistrar.class.getClassLoader(),
                new Class<?>[]{PluginRegistrar.class}, (p, m, a) ->
                        m.getName().equals("services") ? services : p);
    }
}
