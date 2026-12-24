package org.kendar.llm.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.plugin.FilePluginStorage;
import org.kendar.llm.harness.plugin.PluginStorage;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.web.sql.SqlPluginStorage;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Flows and runs follow the store selection: SQL survives a restart, file mode keeps the files. */
class WorkflowStorageBootTest {

    @TempDir
    Path home;

    private PluginStorages storages(ConfigurableApplicationContext c) {
        return c.getBean(AgentHarness.class).services().lookup(PluginStorages.class).orElseThrow();
    }

    /** The store behind {@link #storages}, which only keeps the area of the host from the plugins. */
    private void storedIn(Class<? extends PluginStorages> store, ConfigurableApplicationContext c) {
        PluginStorages real = c.getBean(org.kendar.llm.harness.settings.ConfigProvider.class).pluginStorages();
        assertInstanceOf(store, real);
        storages(c).forPlugin("storetest").put("admin", "docs", "d", RealHttpApp.JSON.createObjectNode().put("n", 1));
        assertEquals(1, real.forPlugin("storetest").get("admin", "docs", "d").orElseThrow().path("n").asInt());
    }

    @Test
    void sqlFlowsAndRunsSurviveARestart() throws Exception {
        Path seed = home.resolve("seed");
        Files.createDirectories(seed);
        Files.writeString(seed.resolve("f.json"), "{\"name\":\"sample\"}");
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w1",
                "--jllm.flows-seed-dir=" + RealHttpApp.slashes(seed))) {
            storedIn(SqlPluginStorage.class, c);
            PluginStorage st = storages(c).forPlugin(SampleFlows.FLOWS_PLUGIN);
            assertTrue(st.get(PluginStorage.GLOBAL, "flows", "sample").isPresent(), "seeded into SQL");
            st.put("admin", "runs", "r1", RealHttpApp.JSON.createObjectNode().put("runId", "r1"));
        }
        assertFalse(Files.exists(home.resolve("w1").resolve(".jllm").resolve("plugin-data")));
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w2")) {
            PluginStorage st = storages(c).forPlugin(SampleFlows.FLOWS_PLUGIN);
            assertTrue(st.get(PluginStorage.GLOBAL, "flows", "sample").isPresent());
            assertEquals("r1", st.get("admin", "runs", "r1").orElseThrow().path("runId").asText());
        }
    }

    @Test
    void fileModeStillUsesFiles() {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w3", "--jllm.store=file",
                "--jllm.webauth-dir=" + RealHttpApp.slashes(home.resolve("webauth")))) {
            storedIn(FilePluginStorage.class, c);
        }
    }
}
