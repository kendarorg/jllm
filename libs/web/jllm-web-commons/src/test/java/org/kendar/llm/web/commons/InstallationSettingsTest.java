package org.kendar.llm.web.commons;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.web.commons.admin.InstallationSettings;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * This deployment's id: generated and persisted on first read when there is a store, stable afterwards, generated
 * once per process without one, and admin-editable, validated.
 */
class InstallationSettingsTest {

    private static InstallationSettings settings(Path dir) throws Exception {
        return new InstallationSettings(new FileSettingsSink(dir.resolve("s.json")));
    }

    @Test
    void generatedOnFirstReadAndStableAfterwards() throws Exception {
        Path dir = Files.createTempDirectory("is");
        InstallationSettings s = settings(dir);
        String id = s.current();
        assertNotNull(id);
        assertTrue(id.matches("[a-z0-9_-]{1,64}"));
        assertEquals(id, s.current(), "the generated id is persisted, not regenerated on every read");
        assertEquals(id, settings(dir).current(), "a fresh reader sees the same id");
        assertTrue(s.editable());
    }

    @Test
    void withoutAStoreItIsGeneratedOncePerProcessAndNotEditable() {
        InstallationSettings s = new InstallationSettings(null);
        String id = s.current();
        assertNotNull(id);
        assertEquals(id, s.current(), "stable for the life of the instance");
        assertFalse(s.editable());
        assertThrows(IllegalStateException.class, () -> s.put("other"));
    }

    @Test
    void anAdminCanSetAValidIdAndItIsValidatedAndPersisted() throws Exception {
        Path dir = Files.createTempDirectory("is");
        InstallationSettings s = settings(dir);
        assertEquals("prod-eu", s.put("prod-eu"));
        assertEquals("prod-eu", s.current());
        assertEquals("prod-eu", settings(dir).current(), "persisted");

        for (String bad : new String[]{"", "  ", "Has Upper", "a b", "x".repeat(65), null}) {
            assertThrows(IllegalArgumentException.class, () -> s.put(bad), String.valueOf(bad));
        }
        assertEquals("prod-eu", s.current(), "unchanged by the rejected attempts");
    }
}
