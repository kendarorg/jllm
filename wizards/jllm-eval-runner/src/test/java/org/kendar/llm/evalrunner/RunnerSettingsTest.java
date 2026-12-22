package org.kendar.llm.evalrunner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunnerSettingsTest {

    @TempDir
    Path dir;

    @Test
    void keysStayInMemory() throws IOException {
        Path file = dir.resolve("settings.json");
        RunnerSettings settings = new RunnerSettings(file);
        settings.setEnvironment(Map.of("ANTHROPIC_API_KEY", "sk-secret", "MY_PROXY_TOKEN", "tok", "DOCKER_HOST", "tcp://h:2375"));
        settings.saveValues("swe-bench", Map.of("limit", "3"));

        String written = Files.readString(file);
        assertFalse(written.contains("sk-secret"));
        assertFalse(written.contains("tok\""));
        assertTrue(written.contains("tcp://h:2375"));
        assertEquals(Set.of("ANTHROPIC_API_KEY", "MY_PROXY_TOKEN"), settings.secretNames());
        assertEquals("sk-secret", settings.environment().get("ANTHROPIC_API_KEY"));

        RunnerSettings reloaded = new RunnerSettings(file);
        assertEquals(Map.of("DOCKER_HOST", "tcp://h:2375"), reloaded.environment());
        assertEquals(Map.of("limit", "3"), reloaded.values("swe-bench"));
    }

    @Test
    void nullKeepsAndEmptyRemoves() {
        RunnerSettings settings = new RunnerSettings(dir.resolve("settings.json"));
        settings.setEnvironment(Map.of("ANTHROPIC_API_KEY", "k", "PRICE_INPUT", "0.1"));
        Map<String, String> changes = new HashMap<>();
        changes.put("ANTHROPIC_API_KEY", null);
        changes.put("PRICE_INPUT", "");
        settings.setEnvironment(changes);
        assertEquals(Map.of("ANTHROPIC_API_KEY", "k"), settings.environment());
    }

    @Test
    void secretsAreTrimmed() {
        RunnerSettings settings = new RunnerSettings(dir.resolve("settings.json"));
        settings.setEnvironment(Map.of("ANTHROPIC_API_KEY", "  sk-ant-x \r\n", "DOCKER_HOST", " tcp://h:2375 "));
        assertEquals("sk-ant-x", settings.environment().get("ANTHROPIC_API_KEY"));
        assertEquals(" tcp://h:2375 ", settings.environment().get("DOCKER_HOST"));
        settings.setEnvironment(Map.of("ANTHROPIC_API_KEY", "   "));
        assertFalse(settings.environment().containsKey("ANTHROPIC_API_KEY"));
        assertThrows(RunnerException.class, () -> settings.setEnvironment(Map.of("ANTHROPIC_API_KEY", "a\nb")));
    }

    @Test
    void refusesBadNamesAndMultilineValues() {
        RunnerSettings settings = new RunnerSettings(dir.resolve("settings.json"));
        assertThrows(RunnerException.class, () -> settings.setEnvironment(Map.of("1BAD", "x")));
        assertThrows(RunnerException.class, () -> settings.setEnvironment(Map.of("A=B", "x")));
        assertThrows(RunnerException.class, () -> settings.setEnvironment(Map.of("GOOD", "a\nb")));
    }
}
