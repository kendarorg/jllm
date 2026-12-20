package org.kendar.llm.setup.draft;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.web.commons.auth.PasswordHasher;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PresetsTest {

    @TempDir
    Path dir;

    private DraftService service() {
        return new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")),
                dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
    }

    private static StartRequest preset(String id, boolean confirm) {
        return new StartRequest("preset", id, null, null, null, null, confirm);
    }

    @Test
    void cliOpenIsTheLocalSandboxWithRunJs() {
        DraftService service = service();

        DraftMeta meta = service.start(preset("cli-open", false));

        assertEquals("preset", meta.source());
        assertEquals("preset:cli-open", meta.origin());
        Map<String, JsonNode> sections = service.sections();
        assertEquals("local", sections.get("sandbox").path("backend").asText());
        assertTrue(sections.get("plugins").path("js").path("enabled").asBoolean());
        assertFalse(sections.containsKey("permissions"));
        WizardChoices choices = service.choices().orElseThrow();
        assertEquals("cli", choices.ui());
        assertEquals("quick", choices.level());
        assertNull(choices.authMode());
        assertEquals("directory", choices.store().kind());
        assertEquals(dir.resolve("project").resolve(".jllm").toAbsolutePath().normalize().toString(),
                choices.store().directory());
        assertTrue(service.users().all().isEmpty());
    }

    @Test
    void cliRunJsDeniesEveryToolButRunJs() {
        DraftService service = service();

        service.start(preset("cli-runjs", false));

        JsonNode deny = service.sections().get("permissions").path("deny");
        assertEquals(1, deny.size());
        String rule = deny.get(0).asText();
        // jllm reads a rule without "(...)" at the end as a tool pattern only, matched against the whole tool name
        assertFalse(rule.endsWith(")"));
        Pattern tools = Pattern.compile(rule);
        assertFalse(tools.matcher("run_js").matches());
        for (String tool : List.of("bash", "read_file", "write_file", "web_fetch", "run_jsx", "mcp__x__run_js", "ask_user")) {
            assertTrue(tools.matcher(tool).matches(), tool);
        }
        assertEquals("standard", service.choices().orElseThrow().level());
    }

    @Test
    void webOpenHasThreeUsersAndASharedLocalDeveloper() {
        DraftService service = service();

        service.start(preset("web-open", false));

        WizardChoices choices = service.choices().orElseThrow();
        assertEquals("web", choices.ui());
        assertEquals("quick", choices.level());
        assertEquals("password", choices.authMode());
        Role developer = service.roles().find("developer").orElseThrow();
        assertEquals(List.of("*"), developer.tools());
        assertEquals("shared-local", developer.settings().get(Role.SANDBOX).path("kind").asText());
        assertGuestAndPasswords(service);
        assertFalse(service.sections().containsKey("sandbox"));
    }

    @Test
    void webHardenedUsesTheHardenedSettingsWithoutAppArmor() {
        DraftService service = service();

        service.start(preset("web-hardened", false));

        assertEquals("hardened", service.choices().orElseThrow().level());
        JsonNode docker = service.sections().get("sandbox").path("docker");
        assertEquals("hardened", docker.path("profile").asText());
        assertEquals("none", docker.path("network").asText());
        assertTrue(docker.path("apparmorProfile").isMissingNode());
        assertTrue(service.sections().get("web").path("blockLocalHost").asBoolean());
        JsonNode sandbox = service.roles().find("developer").orElseThrow().settings().get(Role.SANDBOX);
        assertEquals("docker-isolated", sandbox.path("kind").asText());
        assertEquals("none", sandbox.path("network").asText());
        assertEquals("chat", sandbox.path("scope").asText());
        assertGuestAndPasswords(service);
    }

    private static void assertGuestAndPasswords(DraftService service) {
        Role guest = service.roles().find("guest").orElseThrow();
        assertEquals(List.of("run_js"), guest.tools());
        assertNull(guest.settings().get(Role.SANDBOX));
        Map<String, String> passwords = Map.of("admin", "admin123", "developer", "developer123", "guest", "guest123");
        List<User> users = service.users().all();
        assertEquals(3, users.size());
        for (User user : users) {
            assertTrue(PasswordHasher.verify(user.id(), passwords.get(user.id()), user.password()), user.id());
        }
        assertEquals(User.ADMIN_ROLE, users.stream().filter(u -> u.id().equals("admin")).findFirst().orElseThrow().role());
    }

    @Test
    void aPresetKeepsTheLastFolderAndAsksBeforeReplacingADraft() {
        DraftService service = service();
        service.start(preset("cli-open", false));
        Path folder = dir.resolve("chosen");
        service.saveChoices(service.choices().orElseThrow().withStore(
                new WizardChoices.Store("directory", folder.toString(), null)));

        SetupException e = assertThrows(SetupException.class, () -> service.start(preset("web-open", false)));
        assertEquals(DraftService.OVERWRITE_CODE, e.code());

        service.start(preset("web-open", true));
        assertEquals(folder.toString(), service.choices().orElseThrow().store().directory());
        assertEquals("web", service.choices().orElseThrow().ui());
    }

    @Test
    void anUnknownPresetIsRejected() {
        SetupException e = assertThrows(SetupException.class, () -> service().start(preset("nope", false)));
        assertEquals(400, e.status());
    }
}
