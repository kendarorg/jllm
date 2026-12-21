package org.kendar.llm.harness.settings;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarnessBuilder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class RemovedModelKeysTest {

    @TempDir
    Path tmp;

    private HarnessSettings load(Path explicit, Path project) {
        return HarnessSettingsLoader.loadLayered(new FileSettingsSource(explicit, project), project, k -> null, null,
                new FileFolderTrust(project.resolve("trust.json")), w -> { },
                new org.kendar.llm.harness.safety.ContentWarnings());
    }

    private Path file(String name, String json) throws Exception {
        Path f = tmp.resolve(name);
        Files.writeString(f, json);
        return f;
    }

    @Test
    void fastModelInAFileIsRefusedNamingTheProviderFlag() throws Exception {
        Path f = file("a.json", "{\"fastModel\": {\"name\": \"ollama\"}}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> HarnessSettingsLoader.load(f));
        assertTrue(e.getMessage().contains("fastModel") && e.getMessage().contains("\"fast\": true")
                && e.getMessage().contains("providers"), e.getMessage());
    }

    @Test
    void agentModelInAFileIsRefusedNamingTheAgentAndTheProviderKey() throws Exception {
        Path f = file("b.json", "{\"agents\": [{\"name\": \"scout\", \"model\": {\"name\": \"ollama\"}}]}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> HarnessSettingsLoader.load(f));
        assertTrue(e.getMessage().contains("scout") && e.getMessage().contains("'provider'")
                && e.getMessage().contains("providers"), e.getMessage());
    }

    @Test
    void theRemovedKeysAreRefusedInAnyLayer() throws Exception {
        Path project = tmp.resolve("proj");
        Files.createDirectories(project.resolve(".jllm"));
        Files.writeString(project.resolve(".jllm/settings.json"), "{\"fastModel\": {\"name\": \"x\"}}");
        Path explicit = file("c.json", "{}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> load(explicit, project));
        assertTrue(e.getMessage().contains("fastModel"), e.getMessage());
        Files.writeString(project.resolve(".jllm/settings.json"), "{\"agents\": [{\"name\": \"s\", \"model\": \"m\"}]}");
        e = assertThrows(IllegalArgumentException.class, () -> load(explicit, project));
        assertTrue(e.getMessage().contains("'provider'"), e.getMessage());
    }

    @Test
    void twoProvidersMarkedFastFailTheStartupNamingBoth() throws Exception {
        Path f = file("d.json", "{\"providers\": [{\"name\": \"h1\", \"type\": \"ollama\", \"fast\": true},"
                + "{\"name\": \"h2\", \"type\": \"ollama\", \"fast\": true}]}");
        HarnessSettings settings = HarnessSettingsLoader.load(f);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new AgentHarnessBuilder().settings(settings).activeProvider("h1")
                        .config(org.kendar.llm.harness.HarnessTestSupport.config(tmp)).withoutStandardTools().build());
        assertTrue(e.getMessage().contains("'h1'") && e.getMessage().contains("'h2'")
                && e.getMessage().contains("fast"), e.getMessage());
    }
}
