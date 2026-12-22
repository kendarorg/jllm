package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RolesAndUsersGroupsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ToolCatalog TOOLS = new ToolCatalog();

    @TempDir
    Path dir;

    private DraftService drafts;

    @BeforeEach
    void startDraft() {
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, null, false));
    }

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    private void catalog(String text) throws Exception {
        new CatalogGroup().put(drafts, json(text));
    }

    private void chooseInterface(String ui, String authMode) {
        drafts.saveChoices(new WizardChoices(ui, new WizardChoices.Store("directory", dir.resolve("project").toString(), null),
                "standard", authMode, null, null, null, null));
    }

    @Test
    void roleRoundTripKeepsSandboxBudgetAndLimits() throws Exception {
        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{"
                + "\"name\":\"developers\",\"tools\":[\"read_file\",\"mcp__docs__*\"],\"approval\":\"whitelist\","
                + "\"sandbox\":{\"kind\":\"shared-local\",\"network\":\"none\"},"
                + "\"costBudget\":{\"limitUsd\":20,\"period\":\"month\",\"warnAtPercent\":80,\"action\":\"block\"},"
                + "\"limits\":{\"requestsPerMinute\":30}}]}"));

        JsonNode reopened = new RoleGroup(TOOLS).get(drafts).get("roles").get(0);

        assertEquals("developers", reopened.get("name").asText());
        assertEquals("whitelist", reopened.get("approval").asText());
        assertEquals("shared-local", reopened.get("sandbox").get("kind").asText());
        assertEquals(20.0, reopened.get("costBudget").get("limitUsd").asDouble());
        assertEquals(30, reopened.get("limits").get("requestsPerMinute").asLong());
    }

    @Test
    void dockerRoleOnlyTakesImagesFromTheCatalog() throws Exception {
        catalog("{\"images\":[{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\",\"mode\":\"exposed\"}]}");

        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\",\"tools\":[\"*\"],"
                + "\"sandbox\":{\"kind\":\"docker-open\",\"scope\":\"chat\",\"images\":[\"tools\"]}}]}"));

        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\","
                + "\"tools\":[\"*\"],\"sandbox\":{\"kind\":\"docker-open\",\"scope\":\"chat\",\"images\":[\"unlisted\"]}}]}")));
    }

    @Test
    void imageModeMustMatchTheSandboxKind() throws Exception {
        catalog("{\"images\":[{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\",\"mode\":\"isolated\"}]}");

        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\","
                + "\"tools\":[\"*\"],\"sandbox\":{\"kind\":\"docker-open\",\"scope\":\"chat\",\"images\":[\"tools\"]}}]}")));
    }

    @Test
    void reservedAdminRoleIsRefused() throws Exception {
        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts,
                json("{\"roles\":[{\"name\":\"admin\",\"tools\":[\"*\"]}]}")));
    }

    @Test
    void roleHeldByAUserCannotBeRemoved() throws Exception {
        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"staff\",\"tools\":[\"*\"]}]}"));
        new UserGroup().put(drafts, json("{\"users\":[{\"id\":\"alice\",\"role\":\"staff\",\"password\":\"long-enough-pw\"}]}"));

        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[]}")));
        assertEquals(1, drafts.roles().all().size());
    }

    @Test
    void cliHasNoRoleLoopAndNoUsers() throws Exception {
        chooseInterface("cli", "password");

        JsonNode roles = new RoleGroup(TOOLS).get(drafts);
        JsonNode users = new UserGroup().get(drafts);

        assertFalse(roles.get("web").asBoolean());
        assertEquals(0, roles.get("roles").size());
        assertEquals("default", roles.get("cliRole").get("name").asText());
        assertFalse(users.get("web").asBoolean());
        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[]}")));
        assertThrows(SetupException.class, () -> new UserGroup().put(drafts, json("{\"users\":[]}")));
    }

    @Test
    void cliDefaultRoleStartsWithTheJllmImageAndNoRules() throws Exception {
        chooseInterface("cli", "password");

        JsonNode role = new RoleGroup(TOOLS).get(drafts).get("cliRole");

        assertEquals(org.kendar.llm.harness.HarnessConfig.Docker.DEFAULT_IMAGE, role.get("image").asText());
        assertEquals(0, role.get("deny").size());
        assertEquals(0, role.get("ask").size());
        assertEquals(0, role.get("allow").size());
    }

    @Test
    void cliDefaultRoleSavesRulesAndImageIntoTheSettings() throws Exception {
        chooseInterface("cli", "password");
        drafts.save(Map.of("sandbox", json("{\"docker\":{\"cleanup\":{\"idleMinutes\":30}}}")));

        new RoleGroup(TOOLS).put(drafts, json("{\"cliRole\":{\"deny\":[\"bash(rm -rf)\"],\"ask\":[\"web_fetch\"],"
                + "\"allow\":[\"read_file\"],\"image\":\"python:3.12-slim\"}}"));

        JsonNode role = new RoleGroup(TOOLS).get(drafts).get("cliRole");
        assertEquals("bash(rm -rf)", role.get("deny").get(0).asText());
        assertEquals("web_fetch", role.get("ask").get(0).asText());
        assertEquals("read_file", role.get("allow").get(0).asText());
        assertEquals("python:3.12-slim", role.get("image").asText());
        JsonNode docker = drafts.sections().get("sandbox").get("docker");
        assertEquals(30, docker.get("cleanup").get("idleMinutes").asInt());
        assertEquals("python:3.12-slim", docker.get("image").asText());
    }

    @Test
    void cliDefaultRoleRefusesBadRulesAndImages() throws Exception {
        chooseInterface("cli", "password");

        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts,
                json("{\"cliRole\":{\"deny\":[\"(rm)\"],\"image\":\"python:3\"}}")));
        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts,
                json("{\"cliRole\":{\"deny\":[\"bash[\"],\"image\":\"python:3\"}}")));
        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts,
                json("{\"cliRole\":{\"image\":\"python 3\"}}")));
        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts,
                json("{\"cliRole\":{\"image\":\"\"}}")));
    }

    @Test
    void catalogListsTheStandardToolsWithTheArgumentTheirRulesMatch() throws Exception {
        drafts.save(Map.of("mcpServers", json("[{\"name\":\"docs\",\"url\":\"http://localhost:1/mcp\"}]"),
                "restApis", json("[{\"name\":\"pets\",\"baseUrl\":\"http://localhost:1\",\"openApiUrl\":\"http://localhost:1/o\"}]")));

        JsonNode catalog = new RoleGroup(TOOLS).get(drafts).get("catalog");

        Map<String, String> arguments = new java.util.HashMap<>();
        catalog.get("tools").forEach(t -> arguments.put(t.get("name").asText(),
                t.get("argument").isNull() ? null : t.get("argument").asText()));
        assertEquals("command", arguments.get("bash"));
        assertEquals("path", arguments.get("write_file"));
        assertEquals("url", arguments.get("web_fetch"));
        assertEquals("query", arguments.get("web_search"));
        assertTrue(arguments.containsKey("glob"));
        assertEquals(null, arguments.get("glob"));
        List<String> patterns = new java.util.ArrayList<>();
        catalog.get("sources").forEach(s -> patterns.add(s.get("pattern").asText()));
        assertEquals(List.of("mcp__docs__*", "pets__*"), patterns);
    }

    @Test
    void webRulesApplyToEveryRoleAndAreChecked() throws Exception {
        new RoleGroup(TOOLS).put(drafts, json("{\"rules\":{\"deny\":[\"bash(rm -rf)\"],\"ask\":[],\"allow\":[\"read_file\"]}}"));

        JsonNode rules = new RoleGroup(TOOLS).get(drafts).get("rules");
        assertEquals("bash(rm -rf)", rules.get("deny").get(0).asText());
        assertEquals(0, rules.get("ask").size());
        assertEquals("read_file", rules.get("allow").get(0).asText());
        assertFalse(drafts.sections().get("permissions").has("ask"));
        assertThrows(SetupException.class, () -> new RoleGroup(TOOLS).put(drafts,
                json("{\"rules\":{\"deny\":[\"bash[\"]}}")));

        new RoleGroup(TOOLS).put(drafts, json("{\"rules\":{\"deny\":[],\"ask\":[],\"allow\":[]}}"));
        assertFalse(drafts.sections().containsKey("permissions"));
    }

    @Test
    void newPasswordUserNeedsAPasswordThatIsNotTheDefault() throws Exception {
        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"staff\",\"tools\":[\"*\"]}]}"));

        assertThrows(SetupException.class, () -> new UserGroup().put(drafts, json("{\"users\":[{\"id\":\"bob\",\"role\":\"staff\"}]}")));
        assertThrows(SetupException.class, () -> new UserGroup().put(drafts,
                json("{\"users\":[{\"id\":\"bob\",\"role\":\"staff\",\"password\":\"bob\"}]}")));
        assertThrows(SetupException.class, () -> new UserGroup().put(drafts,
                json("{\"users\":[{\"id\":\"bob\",\"role\":\"staff\",\"password\":\"short\"}]}")));
    }

    @Test
    void passwordIsStoredHashedAndNeverReturned() throws Exception {
        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"staff\",\"tools\":[\"*\"]}]}"));
        new UserGroup().put(drafts, json("{\"users\":[{\"id\":\"alice\",\"name\":\"Alice\",\"role\":\"staff\","
                + "\"password\":\"long-enough-pw\",\"expiresAt\":\"2027-06-30T00:00:00Z\"}]}"));

        var user = drafts.users().find("alice");
        assertTrue(user.isPresent());
        assertNotNull(user.get().password());
        assertTrue(user.get().password().startsWith("pbkdf2$"));
        assertFalse(new UserGroup().get(drafts).toString().contains("long-enough-pw"));
        assertEquals("2027-06-30T00:00:00Z", user.get().expiresAt().toString());
    }

    @Test
    void userWithUnknownRoleIsRefused() throws Exception {
        assertThrows(SetupException.class, () -> new UserGroup().put(drafts,
                json("{\"users\":[{\"id\":\"carol\",\"role\":\"missing\",\"password\":\"long-enough-pw\"}]}")));
    }

    @Test
    void oidcModeDoesNotCreateUsers() throws Exception {
        chooseInterface("web", "oidc");

        assertThrows(SetupException.class, () -> new UserGroup().put(drafts,
                json("{\"users\":[{\"id\":\"dana\",\"role\":\"admin\"}]}")));
    }

    @Test
    void administratorNeverExpires() throws Exception {
        assertThrows(SetupException.class, () -> new UserGroup().put(drafts,
                json("{\"users\":[{\"id\":\"root\",\"role\":\"admin\",\"expiresAt\":\"2027-06-30T00:00:00Z\"}]}")));
        new UserGroup().put(drafts, json("{\"users\":[{\"id\":\"root\",\"role\":\"admin\",\"password\":\"long-enough-pw\","
                + "\"expiresAt\":\"\"}]}"));

        assertEquals(null, drafts.users().find("root").orElseThrow().expiresAt());
    }

    @Test
    void roleToolPermissionsAndOtherSettingsAreEditableAndKeptWhenOmitted() throws Exception {
        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\",\"tools\":[\"*\"],"
                + "\"toolPermissions\":{\"bash\":\"deny\"},\"otherSettings\":{\"scoped-instructions\":true}}]}"));

        JsonNode reopened = new RoleGroup(TOOLS).get(drafts).get("roles").get(0);
        assertEquals("deny", reopened.get("toolPermissions").get("bash").asText());
        assertTrue(reopened.get("otherSettings").get("scoped-instructions").asBoolean());

        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\",\"tools\":[\"read_file\"]}]}"));
        JsonNode kept = new RoleGroup(TOOLS).get(drafts).get("roles").get(0);
        assertEquals("deny", kept.get("toolPermissions").get("bash").asText());
        assertTrue(kept.get("otherSettings").get("scoped-instructions").asBoolean());

        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\",\"tools\":[\"read_file\"],"
                + "\"toolPermissions\":{},\"otherSettings\":{}}]}"));
        JsonNode cleared = new RoleGroup(TOOLS).get(drafts).get("roles").get(0);
        assertEquals(0, cleared.get("toolPermissions").size());
        assertEquals(0, cleared.get("otherSettings").size());
    }

    @Test
    void sandboxLimitsAndCleanupSurviveAFormSave() throws Exception {
        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\",\"tools\":[\"*\"],"
                + "\"sandbox\":{\"kind\":\"docker-open\",\"scope\":\"chat\","
                + "\"cleanup\":{\"idleMinutes\":30}}}]}"));

        new RoleGroup(TOOLS).put(drafts, json("{\"roles\":[{\"name\":\"ops\",\"tools\":[\"*\"],"
                + "\"sandbox\":{\"kind\":\"docker-open\",\"scope\":\"user\"}}]}"));

        var sandbox = drafts.roles().find("ops").orElseThrow().setting("sandbox");
        assertEquals("user", sandbox.get("scope").asText());
        assertEquals(30, sandbox.get("cleanup").get("idleMinutes").asInt());
    }

    @Test
    void rolesAndUsersAreImportedFromADirectorySource() throws Exception {
        Path source = dir.resolve("source");
        java.nio.file.Files.createDirectories(source);
        java.nio.file.Files.writeString(source.resolve("settings.json"), "{}");
        var mapper = new ObjectMapper();
        var sourceRoles = new org.kendar.llm.web.users.FileRoleRepository(source.resolve("webauth/permissions"), mapper);
        sourceRoles.save(new org.kendar.llm.harness.identity.Role("staff", List.of("*"), false, "ask", false,
                Map.of(), Map.of()));
        var sourceUsers = new org.kendar.llm.web.users.FileUserRepository(source.resolve("webauth/users"), mapper, sourceRoles);
        sourceUsers.create("alice", "Alice", "staff", org.kendar.llm.web.commons.auth.PasswordHasher.hash("long-enough-pw"), null);
        sourceUsers.setExpiry("alice", Instant.parse("2027-06-30T00:00:00Z"));
        sourceUsers.setDisabledTools("alice", List.of("bash"));
        sourceUsers.create("root", "Root", "admin", null, null);
        sourceUsers.setExpiry("root", Instant.parse("2027-01-01T00:00:00Z"));

        drafts.start(new StartRequest("directory", null, source.toString(), null, null, null, true));

        assertTrue(drafts.roles().find("staff").isPresent());
        var alice = drafts.users().find("alice").orElseThrow();
        assertEquals("staff", alice.role());
        assertEquals("2027-06-30T00:00:00Z", alice.expiresAt().toString());
        assertEquals(List.of("bash"), alice.disabledTools());
        assertTrue(alice.password().startsWith("pbkdf2$"));
        assertEquals(null, drafts.users().find("root").orElseThrow().expiresAt());
    }
}
