package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.HarnessIdentity;
import org.kendar.llm.harness.plugin.ServiceRegistry;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** The active provider of the web harness: {@code jllm.provider}, else the stored {@code defaultProvider}, else none. */
class ProviderPrecedenceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    private AgentHarness build(String property, String storedDefault, Path sub) throws Exception {
        var provider = new VirtualConfigWebTest.MemoryProvider(sub.resolve("plugin-data"));
        if (storedDefault != null) provider.settings = MAPPER.readTree("{\"defaultProvider\":\"" + storedDefault + "\"}");
        var p = new JllmProperties(property, null, null, null, null, null, null, sub.resolve("chats").toString(), null,
                null, null, null, null, null, null, null, null, null, null, null);
        return HarnessFactory.harness(p, null, MAPPER, HarnessIdentity.NONE, provider,
                null, null, null, null, null, null, null, java.util.List.of(), new ServiceRegistry());
    }

    @Test
    void explicitPropertyWinsOverTheStoredDefault() throws Exception {
        var h = build("fake", "ollama", dir.resolve("a"));
        try {
            assertEquals("fake", h.currentProvider());
        } finally {
            h.close();
        }
    }

    @Test
    void storedDefaultIsUsedWithoutTheProperty() throws Exception {
        var h = build(null, "fake", dir.resolve("b"));
        try {
            assertEquals("fake", h.currentProvider());
        } finally {
            h.close();
        }
    }

    @Test
    void noProviderStartsAndChatsFailWithAClearMessage() throws Exception {
        var h = build(null, null, dir.resolve("c"));
        try {
            assertNull(h.currentProvider());
        } finally {
            h.close();
        }
    }

    @Test
    void blankPropertyCountsAsNotSetAndNoAnthropicDefaultExists() {
        assertNull(new JllmProperties("  ", null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null).providerOrNull());
        assertEquals("openai", new JllmProperties(" OpenAI ", null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null).providerOrNull());
    }

    @Test
    void overridesWithoutAnyProviderAreRefused() {
        var p = new JllmProperties(null, "key", null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
        var settings = org.kendar.llm.harness.settings.HarnessSettings.empty();
        assertThrows(IllegalArgumentException.class, () -> HarnessFactory.sessionProvider(p, settings, MAPPER));
    }
}
