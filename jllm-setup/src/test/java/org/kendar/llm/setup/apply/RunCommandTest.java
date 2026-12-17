package org.kendar.llm.setup.apply;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.api.SetupApi;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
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
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, false));
    }

    @Test
    void webOidcCommandUsesSecretEnvReferenceAndNoSecret() {
        Path target = dir.resolve("my app");
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", target.toString()), "hardened", "oidc",
                new WizardChoices.Oidc("https://idp.example.com", "jllm", "https://jllm.example.com"), null));

        String command = RunCommand.compose(drafts).at("/commands/0/command").asText();

        assertTrue(command.contains("--jllm.auth.mode=oidc"));
        assertTrue(command.contains("--jllm.auth.oidc.client-secret=env:JLLM_OIDC_CLIENT_SECRET"));
        assertTrue(command.contains(RunCommand.quote("--jllm.webauth-dir=" + target.resolve("webauth"), WINDOWS)));
        assertFalse(command.contains("password"));
    }

    @Test
    void cliCommandPointsAtSettingsFile() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString()), "standard", null, null, null));

        String command = RunCommand.compose(drafts).at("/commands/0/command").asText();

        assertTrue(command.startsWith("java -jar jllm-cli/target/jllm-cli-3.0.0-jllm.jar --settings "));
        assertTrue(command.endsWith(RunCommand.quote(dir.resolve("t").resolve(Target.CLI_SETTINGS).toString(), WINDOWS)));
        assertFalse(command.contains("--dangerously-skip-permissions"));
    }

    @Test
    void optionsAddOnlyTheChosenFlagsAndRejectABadPort() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString()), "standard", null, null, null));
        String cli = RunCommand.compose(drafts, new RunCommand.Options(null, true, false)).at("/commands/0/command").asText();
        assertTrue(cli.contains(" --small-model"));
        assertFalse(cli.contains("--trust-project"));

        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString()), "standard", "password", null, null));
        String web = RunCommand.compose(drafts, new RunCommand.Options(9090, false, false)).at("/commands/0/command").asText();
        assertTrue(web.contains("--server.port=9090"));
        assertFalse(RunCommand.compose(drafts).at("/commands/0/command").asText().contains("--server.port"));
        assertThrows(org.kendar.llm.setup.SetupException.class,
                () -> RunCommand.compose(drafts, new RunCommand.Options(70000, false, false)));
    }

    @Test
    void scriptsAreProducedForEachShell() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("my dir").toString()), "standard", null, null, null));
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
}
