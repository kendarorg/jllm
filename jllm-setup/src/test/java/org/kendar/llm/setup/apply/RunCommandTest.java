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
        assertTrue(command.contains("'--jllm.webauth-dir=" + target.resolve("webauth") + "'"));
        assertFalse(command.contains("password"));
    }

    @Test
    void cliCommandPointsAtSettingsFile() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString()), "standard", null, null, null));

        String command = RunCommand.compose(drafts).at("/commands/0/command").asText();

        assertTrue(command.startsWith("java -jar jllm-cli/target/jllm-cli-3.0.0-jllm.jar --settings "));
        assertTrue(command.endsWith("/settings.json"));
        assertFalse(command.contains("--dangerously-skip-permissions"));
    }

    @Test
    void routeRefusesToComposeBeforeStartGroupIsDone() {
        SetupApi.Response response = new SetupApi(drafts).handle("GET", "/api/run", null);

        assertEquals(409, response.status());
        assertTrue(response.body().contains("no_choices"));
    }
}
