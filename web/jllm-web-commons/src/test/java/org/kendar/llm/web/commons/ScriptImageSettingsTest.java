package org.kendar.llm.web.commons;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.web.commons.admin.ImageSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The image of the container script strategy: stored with the allowed images, validated, empty by default. */
class ScriptImageSettingsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ImageSettings settings(Path dir) throws Exception {
        return new ImageSettings(new FileSettingsSink(dir.resolve("s.json")));
    }

    @Test
    void emptyByDefaultAndWithoutAStore() throws Exception {
        assertNull(settings(Files.createTempDirectory("si")).scriptImage());
        assertNull(new ImageSettings(null).scriptImage());
    }

    @Test
    void storedValidatedAndSeenByAFreshReader() throws Exception {
        Path dir = Files.createTempDirectory("si");
        ImageSettings s = settings(dir);
        String digest = "sha256:" + "c".repeat(64);
        s.put(JSON.readTree("{\"images\":[],\"scriptImage\":\"jllm-sandbox:js@" + digest + "\"}"), Map.of());
        assertEquals("jllm-sandbox:js@" + digest, s.scriptImage());
        assertTrue(s.view(java.util.List.of()).path("scriptImagePinned").asBoolean());
        assertEquals("jllm-sandbox:js@" + digest, settings(dir).scriptImage(), "persisted");

        s.put(JSON.readTree("{\"images\":[],\"scriptImage\":\"  jllm-sandbox:js \"}"), Map.of());
        assertEquals("jllm-sandbox:js", s.scriptImage());
        assertFalse(s.view(java.util.List.of()).path("scriptImagePinned").asBoolean(), "a bare tag is reported as not pinned");

        s.put(JSON.readTree("{\"images\":[],\"scriptImage\":null}"), Map.of());
        assertNull(s.scriptImage(), "cleared: the chat's sandbox container is used");
        s.put(JSON.readTree("{\"images\":[],\"scriptImage\":\"\"}"), Map.of());
        assertNull(s.scriptImage());
        assertFalse(s.view(java.util.List.of()).has("scriptImage"));
    }

    @Test
    void anInvalidReferenceIsRefusedAndTheOldValueStays() throws Exception {
        ImageSettings s = settings(Files.createTempDirectory("si"));
        s.put(JSON.readTree("{\"images\":[],\"scriptImage\":\"good:1\"}"), Map.of());
        for (String bad : new String[]{"\"a b\"", "\"-rm\"", "\"x;y\"", "\"repo@sha256:12\"", "5", "true"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> s.put(JSON.readTree("{\"images\":[],\"scriptImage\":" + bad + "}"), Map.of()), bad);
        }
        assertEquals("good:1", s.scriptImage());
    }
}
