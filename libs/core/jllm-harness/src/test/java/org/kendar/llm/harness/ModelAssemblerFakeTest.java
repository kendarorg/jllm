package org.kendar.llm.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModelAssemblerFakeTest {

    @TempDir
    Path dir;

    private int parallelFor(String provider) throws Exception {
        Path f = Files.writeString(dir.resolve("settings.json"), "{\"execution\":{\"maxParallel\":4},"
                + "\"providers\":[{\"name\":\"" + provider + "\",\"type\":\"" + provider + "\",\"apiKey\":\"k\"}],"
                + "\"defaultProvider\":\"" + provider + "\"}");
        HarnessSettings s = HarnessSettingsLoader.load(f, k -> null);
        return ModelAssembler.assemble(s, HarnessConfig.defaults(), new ObjectMapper(), null, null, null, null, null,
                HarnessMetrics.noop(), null).maxParallel();
    }

    @Test
    void fakeProviderForcesParallelismToOne() throws Exception {
        assertEquals(1, parallelFor("fake"));
    }

    @Test
    void otherProvidersKeepTheConfiguredParallelism() throws Exception {
        assertEquals(4, parallelFor("anthropic"));
    }

    @Test
    void noProviderStartsWithAFailingClientOnlyWhenAsked() throws Exception {
        Path f = Files.writeString(dir.resolve("none.json"), "{}");
        HarnessSettings s = HarnessSettingsLoader.load(f, k -> null);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> ModelAssembler.assemble(
                s, HarnessConfig.defaults(), new ObjectMapper(), null, null, null, null, null, HarnessMetrics.noop(), null));
        var models = ModelAssembler.assemble(s, HarnessConfig.defaults(), new ObjectMapper(), null, null, null, null,
                null, HarnessMetrics.noop(), "no provider configured");
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> models.client().simpleComplete("c", "s", "u", 10));
        assertEquals("no provider configured", e.getMessage());
        org.junit.jupiter.api.Assertions.assertNull(models.modelSwitch().name());
    }

    @Test
    void anUnknownDefaultOrActiveProviderFailsNamingItAndListingTheKnownOnes() throws Exception {
        Path f = Files.writeString(dir.resolve("ghost.json"), "{\"defaultProvider\": \"ghost\"}");
        HarnessSettings s = HarnessSettingsLoader.load(f, k -> null);
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ModelAssembler.assemble(
                s, HarnessConfig.defaults(), new ObjectMapper(), null, null, null, null, null, HarnessMetrics.noop(),
                "no provider configured"));
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("Unknown provider 'ghost'")
                && e.getMessage().contains("anthropic"), e.getMessage());
        var e2 = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> ModelAssembler.assemble(
                HarnessSettings.empty(), HarnessConfig.defaults(), new ObjectMapper(), null, null, "ghost2", null,
                null, HarnessMetrics.noop(), null));
        org.junit.jupiter.api.Assertions.assertTrue(e2.getMessage().contains("'ghost2'"), e2.getMessage());
    }
}
