package org.kendar.llm.setup.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.api.SetupApi;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.*;

class RunCommandTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().startsWith("windows");

    @Test
    void quotingFollowsTheShellOfEachPlatform() {
        assertEquals("plain/path.json", RunCommand.quote("plain/path.json", false));
        assertEquals("'/my app/it'\\''s'", RunCommand.quote("/my app/it's", false));
        assertEquals("C:\\work\\settings.json", RunCommand.quote("C:\\work\\settings.json", true));
        assertEquals("\"C:\\my app\\settings.json\"", RunCommand.quote("C:\\my app\\settings.json", true));
    }

    @TempDir
    Path dir;
    private DraftService drafts;

    @BeforeEach
    void startDraft() {
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, null, false));
    }

    @Test
    void webOidcCommandUsesSecretEnvReferenceAndNoSecret() {
        Path target = dir.resolve("my app");
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", target.toString(), null), "hardened", "oidc",
                new WizardChoices.Oidc("https://idp.example.com", "jllm", "https://jllm.example.com"), null, null, null));

        String command = RunCommand.compose(drafts).at("/commands/0/command").asText();

        assertTrue(command.contains("--jllm.auth.mode=oidc"));
        assertTrue(command.contains("--jllm.auth.oidc.client-secret=env:JLLM_OIDC_CLIENT_SECRET"));
        assertTrue(command.contains(RunCommand.quote("--jllm.webauth-dir=" + target.resolve("webauth"), WINDOWS)));
        assertFalse(command.contains("password"));
    }

    @Test
    void aSharedLocalRoleAddsTheBwrapSwitchOffLinuxOnly() {
        drafts.start(new StartRequest("preset", "web-open", null, null, null, null, true));
        boolean linux = System.getProperty("os.name", "").toLowerCase().startsWith("linux");

        String open = RunCommand.compose(drafts).at("/commands/0/command").asText();
        assertEquals(!linux, open.contains(RunCommand.ALLOW_MISSING_BWRAP));

        drafts.start(new StartRequest("preset", "web-hardened", null, null, null, null, true));
        String hardened = RunCommand.compose(drafts).at("/commands/0/command").asText();
        assertFalse(hardened.contains(RunCommand.ALLOW_MISSING_BWRAP));
    }

    @Test
    void cliCommandPointsAtSettingsFile() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "standard", null, null, null, null, null));

        String command = RunCommand.compose(drafts).at("/commands/0/command").asText();

        assertTrue(command.startsWith("java -jar jllm-cli.jar --settings "));
        assertTrue(command.endsWith(RunCommand.quote(dir.resolve("t").resolve(Target.CLI_SETTINGS).toString(), WINDOWS)));
        assertFalse(command.contains("--dangerously-skip-permissions"));
    }

    @Test
    void optionsAddOnlyTheChosenFlagsAndRejectABadPort() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "standard", null, null, null, null, null));
        String cli = RunCommand.compose(drafts, new RunCommand.Options(null, true, false, null, null)).at("/commands/0/command").asText();
        assertTrue(cli.contains(" --small-model"));
        assertFalse(cli.contains("--trust-project"));

        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "standard", "password", null, null, null, null));
        String web = RunCommand.compose(drafts, new RunCommand.Options(9090, false, false, null, null)).at("/commands/0/command").asText();
        assertTrue(web.contains("--server.port=9090"));
        // the last options are kept in setup.json: the plain command reuses them until they change
        var saved = RunCommand.compose(drafts);
        assertTrue(saved.at("/commands/0/command").asText().contains("--server.port=9090"));
        assertEquals(9090, saved.at("/options/port").asInt());
        RunCommand.compose(drafts, new RunCommand.Options(null, false, false, null, null));
        assertFalse(RunCommand.compose(drafts).at("/commands/0/command").asText().contains("--server.port"));
        assertThrows(org.kendar.llm.setup.SetupException.class,
                () -> RunCommand.compose(drafts, new RunCommand.Options(70000, false, false, null, null)));
    }

    @Test
    void scriptsAreProducedForEachShell() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("my dir").toString(), null), "standard", null, null, null, null, null));
        var scripts = RunCommand.compose(drafts).at("/commands/0/scripts");

        String sh = scripts.get("sh").asText();
        assertTrue(sh.startsWith("#!/bin/sh\n"));
        assertTrue(sh.contains("exec java -jar "));
        assertTrue(sh.contains("'") && sh.endsWith(" \"$@\"\n"));
        String bat = scripts.get("bat").asText();
        assertTrue(bat.startsWith("@echo off\r\n"));
        assertTrue(bat.endsWith(" %*\r\n"));
        String ps1 = scripts.get("ps1").asText();
        assertTrue(ps1.contains("java -jar "));
        assertTrue(ps1.contains("my dir"));
        assertTrue(ps1.endsWith(" @args\n"));
        assertEquals("'it''s here'", RunCommand.quotePowerShell("it's here"));
    }

    @Test
    void routeRefusesToComposeBeforeStartGroupIsDone() {
        SetupApi.Response response = new SetupApi(drafts).handle("GET", "/api/run", null);

        assertEquals(409, response.status());
        assertTrue(response.body().contains("no_choices"));
    }

    @Test
    void chosenJarsAndPluginFolderAreUsedAndKept() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", null, null, "/opt/plugins", null, null));

        String command = RunCommand.compose(drafts, new RunCommand.Options(null, false, false, null, "/opt/jllm/cli.jar"))
                .at("/commands/0/command").asText();

        assertTrue(command.startsWith("java -jar /opt/jllm/cli.jar --settings "));
        assertTrue(command.contains(" --plugin-dir /opt/plugins"));
        assertEquals("/opt/jllm/cli.jar", drafts.choices().orElseThrow().cliJar());
        assertTrue(RunCommand.compose(drafts).at("/commands/0/command").asText().startsWith("java -jar /opt/jllm/cli.jar "));
    }

    @Test
    void jarIsFoundUnderTheStartFolderWhenNotChosen() throws Exception {
        Path target = java.nio.file.Files.createDirectories(dir.resolve("project").resolve("jllm-web").resolve("target"));
        java.nio.file.Files.writeString(target.resolve("jllm-web-9.9.9.jar"), "");
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", "password", null, null, null, null));

        var composed = RunCommand.compose(drafts);

        assertEquals(target.resolve("jllm-web-9.9.9.jar").toString(), composed.get("webJar").asText());
    }

    @Test
    void webTargetHasOnlyTheWebCommandWithPluginFolder() {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", "password", null, "/opt/plugins", "/opt/web.jar", null));

        var commands = RunCommand.compose(drafts).get("commands");

        assertEquals(1, commands.size());
        assertEquals("web", commands.get(0).get("solution").asText());
        assertTrue(commands.get(0).get("command").asText().contains("--jllm.plugin-dir=/opt/plugins"));
    }

    @Test
    void sqlCommandNamesTheAppliedDatabaseAndTurnsSeedingOff() {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("sql", null, "jdbc:postgresql://db:5432/jllm"),
                "standard", "password", null, null, "/opt/web.jar", null));

        var entry = RunCommand.compose(drafts).at("/commands/0");
        String command = entry.get("command").asText();

        assertTrue(command.contains("--jllm.store=sql"));
        assertTrue(command.contains("--jllm.sql.url=jdbc:postgresql://db:5432/jllm"));
        assertTrue(command.contains("--jllm.sql.seed=false"));
        assertTrue(entry.get("notes").toString().contains("JLLM_SQL_PASSWORD"));
    }

    @Test
    void releaseLayoutJarsAreFoundAndWebLoadsGraalJsFromLibExt() throws Exception {
        Path release = dir.resolve("project");
        Path libExt = java.nio.file.Files.createDirectories(release.resolve("lib-ext").resolve("sql"));
        java.nio.file.Files.writeString(release.resolve("jllm-web.jar"), "");
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", "password", null, null, null, null));

        var composed = RunCommand.compose(drafts);
        String command = composed.at("/commands/0/command").asText();

        assertEquals(release.resolve("jllm-web.jar").toString(), composed.get("webJar").asText());
        Path ext = libExt.getParent();
        assertTrue(command.contains(RunCommand.quote("-Dloader.path=" + ext, WINDOWS) + " "));
        assertTrue(command.contains(RunCommand.quote("-Djllm.graal.dir=" + ext, WINDOWS)));
        assertFalse(command.contains("cluster"));
        assertFalse(command.contains(ext.resolve("sql").toString()));
    }

    @Test
    void sqlTargetAddsTheSqlStoreJarsToTheLoaderPath() throws Exception {
        Path release = dir.resolve("project");
        Path sql = java.nio.file.Files.createDirectories(release.resolve("lib-ext").resolve("sql"));
        java.nio.file.Files.writeString(release.resolve("jllm-web.jar"), "");
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("sql", null, "jdbc:sqlite:/data/jllm.db"),
                "standard", "password", null, null, null, null));

        var entry = RunCommand.compose(drafts).at("/commands/0");

        assertTrue(entry.get("command").asText().contains(
                RunCommand.quote("-Dloader.path=" + sql.getParent() + "," + sql, WINDOWS)));
        assertFalse(entry.get("notes").toString().contains("lib-ext/sql"));
    }

    @Test
    void jarIsFoundBesideSetupJsonWhenStartedFromAnotherFolder() throws Exception {
        // setup.json sits in dir (the release folder); the setup was started in dir/project
        java.nio.file.Files.writeString(dir.resolve("jllm-cli.jar"), "");
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", null, null, null, null, null));

        assertEquals(dir.resolve("jllm-cli.jar").toAbsolutePath().normalize().toString(),
                RunCommand.compose(drafts).get("cliJar").asText());
        assertNull(drafts.choices().orElseThrow().cliJar());
    }

    @Test
    void cliPutsGraalJsOnTheClassPathWhenLibExtIsNextToTheJar() throws Exception {
        Path release = dir.resolve("project");
        Path libExt = java.nio.file.Files.createDirectories(release.resolve("lib-ext"));
        java.nio.file.Files.writeString(release.resolve("jllm-cli.jar"), "");
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", null, null, null, null, null));

        String command = RunCommand.compose(drafts).at("/commands/0/command").asText();

        String cp = release.resolve("jllm-cli.jar") + (WINDOWS ? ";" : ":") + libExt + java.io.File.separator + "*";
        assertTrue(command.contains(" -cp " + RunCommand.quote(cp, WINDOWS) + " org.kendar.llm.cli.Main --settings "));
        assertFalse(command.contains("-jar"));
    }

    @Test
    void withoutLibExtTheCommandSaysRunJsIsOff() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", null, null, null, null, null));

        assertTrue(RunCommand.compose(drafts).at("/commands/0/notes").toString().contains("run_js"));
    }

    @Test
    void passwordParametersAreStrippedFromTheStoredUrl() {
        assertEquals("jdbc:postgresql://db/jllm?ssl=true",
                Applier.withoutPassword("jdbc:postgresql://db/jllm?password=x&ssl=true"));
        assertEquals("jdbc:postgresql://db/jllm?ssl=true",
                Applier.withoutPassword("jdbc:postgresql://db/jllm?ssl=true&Password=x"));
        assertEquals("jdbc:sqlite:/data/jllm.db", Applier.withoutPassword("jdbc:sqlite:/data/jllm.db"));
    }

    @Test
    void powerShellQuotesWhatItWouldSplitOrRead() {
        // Windows PowerShell splits -Dloader.path=x at the dot; @ splats and , builds an array
        assertEquals("'-Dloader.path=C:\\a\\lib-ext'", RunCommand.quotePowerShell("-Dloader.path=C:\\a\\lib-ext"));
        assertEquals("'-Dloader.path=C:\\a\\lib-ext'", RunCommand.quote("-Dloader.path=C:\\a\\lib-ext", true).replace('"', '\''));
        assertEquals("--jllm.store=sql", RunCommand.quotePowerShell("--jllm.store=sql"));
        assertEquals("-jar", RunCommand.quotePowerShell("-jar"));
        assertEquals("'@x'", RunCommand.quotePowerShell("@x"));
        assertEquals("'a,b'", RunCommand.quotePowerShell("a,b"));
        // typographic single quotes end a PowerShell string too: doubled like '
        assertEquals("'a\u2019\u2019; calc; \u2019\u2019b'", RunCommand.quotePowerShell("a\u2019; calc; \u2019b"));
        assertEquals("'$(calc)'", RunCommand.quotePowerShell("$(calc)"));
    }

    @Test
    void aValueWithALineBreakOrDoubleQuoteIsRefused() {
        for (String clientId : new String[]{"jllm\ncalc", "jllm\"&calc&\""}) {
            drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                    "standard", "oidc", new WizardChoices.Oidc("https://idp.example.com", clientId, "https://jllm.example.com"),
                    null, null, null));
            assertThrows(org.kendar.llm.setup.SetupException.class, () -> RunCommand.compose(drafts), clientId);
        }
    }

    @Test
    void aNoteNeverBreaksOutOfItsCommentLine() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null),
                "standard", null, null, null, null, null));
        // the note names the missing jar; the jar itself is an argument and is refused, so check the script writer alone
        String note = RunCommand.oneLine("The jar /x\nrm -rf ~\r\nis missing");
        assertFalse(note.contains("\n") || note.contains("\r"));
        assertEquals("The jar /x rm -rf ~ is missing", note);
    }

    @Test
    void onlyPlainlyNamedJarsAreFound() throws Exception {
        Path folder = java.nio.file.Files.createDirectories(dir.resolve("found"));
        java.nio.file.Files.writeString(folder.resolve("jllm-web-zz$(calc).jar"), "");
        java.nio.file.Files.writeString(folder.resolve("jllm-web-1.0.jar"), "");
        assertEquals(folder.resolve("jllm-web-1.0.jar").toAbsolutePath().normalize().toString(),
                RunCommand.jar(null, dir.resolve("none"), folder, "jllm-web"));
        java.nio.file.Files.delete(folder.resolve("jllm-web-1.0.jar"));
        assertNull(RunCommand.jar(null, dir.resolve("none"), folder, "jllm-web"));
    }

    @Test
    void everyPasswordFormIsStrippedFromTheStoredUrl() {
        assertEquals("jdbc:mysql://jllm@db:3306/jllm", Applier.withoutPassword("jdbc:mysql://jllm:s3cr@t@db:3306/jllm"));
        assertEquals("jdbc:mysql://db/jllm?user=a", Applier.withoutPassword("jdbc:mysql://db/jllm?user=a&password1=x&password2=y"));
        assertEquals("jdbc:mysql://address=(host=db)(port=3306)/jllm",
                Applier.withoutPassword("jdbc:mysql://address=(host=db)(port=3306)(password=x)/jllm"));
        assertEquals("jdbc:mysql://db:3306,db2:3306/jllm", Applier.withoutPassword("jdbc:mysql://db:3306,db2:3306/jllm"));
    }
}
