package org.kendar.llm.setup.draft;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;

class SetupFileTest {

    @TempDir
    Path dir;

    @Test
    void pathsInsideTheFolderAreWrittenRelativeAndReadBackAbsolute() throws Exception {
        Path release = dir.resolve("jllm-3.0.0");
        Path outside = dir.resolve("elsewhere").resolve("store").toAbsolutePath();
        SetupFile setup = new SetupFile(release.resolve(SetupFile.NAME));
        setup.writeChoices(new WizardChoices("web", new WizardChoices.Store("directory", outside.toString(), null),
                "standard", "password", null, release.resolve("plugins").toString(),
                release.resolve("jllm-web.jar").toString(), null));
        setup.writeDraftDir(release.resolve("draft"));

        String json = Files.readString(release.resolve(SetupFile.NAME));
        assertTrue(json.contains("\"pluginDir\" : \"plugins\""), json);
        assertTrue(json.contains("\"webJar\" : \"jllm-web.jar\""), json);
        assertTrue(json.contains("\"draftDir\" : \"draft\""), json);

        // the folder moves: the relative paths follow it, the outside one stays
        Path moved = dir.resolve("moved");
        Files.move(release, moved);
        SetupFile reread = new SetupFile(moved.resolve(SetupFile.NAME));
        WizardChoices choices = reread.choices().orElseThrow();
        assertEquals(moved.resolve("plugins").toString(), choices.pluginDir());
        assertEquals(moved.resolve("jllm-web.jar").toString(), choices.webJar());
        assertEquals(outside.toString(), choices.store().directory());
        assertEquals(moved.resolve("draft").toString(), reread.draftDir().orElseThrow());
    }

    @Test
    void rootedPathsStayAsGiven() {
        SetupFile setup = new SetupFile(dir.resolve(SetupFile.NAME));
        assertEquals("/opt/plugins", setup.fromFile(setup.toFile("/opt/plugins")));
        assertNull(setup.toFile(null));
    }

    @Test
    void runOptionsDefaultUntilSaved() {
        SetupFile setup = new SetupFile(dir.resolve(SetupFile.NAME));
        assertEquals(SetupFile.Run.DEFAULT, setup.run());
        setup.writeRun(new SetupFile.Run(9090, true, false));
        assertEquals(new SetupFile.Run(9090, true, false), new SetupFile(dir.resolve(SetupFile.NAME)).run());
    }

    @Test
    void fileGoesBesideAWritableJarElseInTheFallback() throws Exception {
        Path jar = Files.writeString(dir.resolve("jllm-setup.jar"), "");
        assertEquals(dir.resolve(SetupFile.NAME).toAbsolutePath().normalize(),
                SetupFile.beside(jar, dir.resolve("fallback")).file());
        assertEquals(dir.resolve("fallback").resolve(SetupFile.NAME).toAbsolutePath().normalize(),
                SetupFile.beside(dir.resolve("classes"), dir.resolve("fallback")).file());
        assertEquals(dir.resolve("fallback").resolve(SetupFile.NAME).toAbsolutePath().normalize(),
                SetupFile.beside(null, dir.resolve("fallback")).file());
    }

    @Test
    void choicesSurviveANewStartSource() {
        SetupFile setup = new SetupFile(dir.resolve(SetupFile.NAME));
        DraftService drafts = new DraftService(new DraftStore(dir.resolve("draft")), setup, dir.resolve("project"),
                dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, null, false));
        drafts.saveJars(dir.resolve("web.jar").toString(), null);

        drafts.start(new StartRequest("empty", null, null, null, null, null, true));

        assertEquals(dir.resolve("web.jar").toString(), drafts.choices().orElseThrow().webJar());
        assertFalse(Files.exists(dir.resolve("draft").resolve("choices.json")));
    }
}
