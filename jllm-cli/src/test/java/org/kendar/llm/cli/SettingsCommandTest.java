package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.settings.FileSettingsSink;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** {@code /settings export|import} over the settings file sink. */
class SettingsCommandTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    @Test
    void exportThenImportMovesTheSections() throws Exception {
        var source = new FileSettingsSink(tmp.resolve("a/settings.json"));
        source.put("maxTurns", MAPPER.readTree("12"));
        source.put("docker", MAPPER.readTree("{\"image\":\"x\"}"));
        Path out = tmp.resolve("out/export.json");
        assertTrue(new SettingsCommand(source).run("/settings export " + out).startsWith("exported 2"));

        var target = new FileSettingsSink(tmp.resolve("b/settings.json"));
        target.put("other", MAPPER.readTree("true"));
        assertTrue(new SettingsCommand(target).run("/settings import " + out).startsWith("imported 2"));
        assertEquals(12, target.get("maxTurns").orElseThrow().asInt());
        assertEquals("x", target.get("docker").orElseThrow().path("image").asText());
        assertTrue(target.get("other").isPresent(), "sections not in the file stay");
    }

    @Test
    void badInputIsReportedNotThrown() throws Exception {
        var sink = new FileSettingsSink(tmp.resolve("s.json"));
        var cmd = new SettingsCommand(sink);
        assertTrue(cmd.run("/settings").startsWith("/settings export"));
        assertTrue(cmd.run("/settings import " + tmp.resolve("missing.json")).startsWith("settings import failed"));
        Path bad = tmp.resolve("bad.json");
        Files.writeString(bad, "[1]");
        assertTrue(cmd.run("/settings import " + bad).startsWith("settings import failed"));
        assertTrue(SettingsCommand.is("/settings export x"));
        assertFalse(SettingsCommand.is("/settingsx"));
    }
}
