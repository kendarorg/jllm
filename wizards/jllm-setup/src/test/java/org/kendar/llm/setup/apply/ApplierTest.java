package org.kendar.llm.setup.apply;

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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ApplierTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;
    private DraftService drafts;
    private Path store;

    @BeforeEach
    void startDraft() {
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, null, false));
        store = dir.resolve("target");
    }

    private void choose(String ui, String level, String authMode) {
        drafts.saveChoices(new WizardChoices(ui, new WizardChoices.Store("directory", store.toString(), null), level, authMode, null, null, null, null));
    }

    private void sections(Map<String, JsonNode> values) {
        drafts.save(values);
    }

    private JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    private void writeRole(String name, String kind) throws Exception {
        Files.createDirectories(drafts.permissionsDir());
        Files.writeString(drafts.permissionsDir().resolve(name + ".json"),
                "{\"tools\":[\"read\"],\"readOnly\":false,\"approval\":\"ask\",\"unattended\":false,"
                        + "\"toolPermissions\":{},\"sandbox\":{\"kind\":\"" + kind + "\"}}");
    }

    private void writeUser(String id, String password) throws Exception {
        Files.createDirectories(drafts.usersDir());
        String pass = password == null ? "" : ",\"password\":\"" + password + "\"";
        Files.writeString(drafts.usersDir().resolve(id + ".json"),
                "{\"name\":\"" + id + "\",\"role\":\"admin\"" + pass + "}");
    }

    @Test
    void cliApplyNeedsConfirmForWeakerSettings() throws Exception {
        choose("cli", "quick", null);
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"standard\"}}")));
        Applier applier = new Applier(drafts);

        SetupException e = assertThrows(SetupException.class,
                () -> applier.apply(new Applier.Request(List.of(), null, null, null)));
        assertEquals("confirmation_required", e.code());
        assertFalse(Files.exists(store.resolve("settings.json")));

        JsonNode result = MAPPER.valueToTree(applier.apply(new Applier.Request(List.of("level"), null, null, null)));
        assertTrue(result.path("applied").asBoolean());
        JsonNode written = MAPPER.readTree(store.resolve("settings.json").toFile());
        assertEquals("standard", written.at("/sandbox/docker/profile").asText());
    }

    @Test
    void existingFilesAreBackedUpBeforeSwap() throws Exception {
        choose("cli", "hardened", null);
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}")));
        Files.createDirectories(store);
        Files.writeString(store.resolve("settings.json"), "{\"old\":true}");

        new Applier(drafts).apply(new Applier.Request(List.of(), null, null, null));

        assertTrue(Files.readString(store.resolve("settings.json")).contains("hardened"));
        try (var backups = Files.walk(dir.resolve("draft").resolve("backups"))) {
            assertTrue(backups.anyMatch(p -> p.getFileName().toString().equals("settings.json")
                    && p.toString().contains("apply-")));
        }
    }

    @Test
    void webApplyWritesWebauthLayout() throws Exception {
        choose("web", "hardened", "password");
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}")));
        writeRole("analyst", "none");
        writeUser("ann", "hash-ann");
        Applier applier = new Applier(drafts);

        applier.apply(new Applier.Request(List.of("role-kind:analyst"), null, null, null));

        Path webauth = store.resolve("webauth");
        assertTrue(Files.isRegularFile(webauth.resolve("stored-settings.json")));
        assertTrue(Files.isRegularFile(webauth.resolve("permissions").resolve("analyst.json")));
        assertTrue(Files.isRegularFile(webauth.resolve("users").resolve("ann.json")));
    }

    @Test
    void userWithoutPasswordIsRefused() throws Exception {
        choose("web", "hardened", "password");
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}")));
        writeUser("ann", null);
        Applier applier = new Applier(drafts);

        SetupException e = assertThrows(SetupException.class,
                () -> applier.apply(new Applier.Request(List.of(), null, null, null)));
        assertEquals("validation_failed", e.code());
        assertFalse(Files.exists(store.resolve("webauth")));
    }

    @Test
    void webTargetWithoutDirectoryIsRefused() {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", null, null), "hardened", "password", null, null, null, null));
        Applier applier = new Applier(drafts);

        SetupException e = assertThrows(SetupException.class,
                () -> applier.apply(new Applier.Request(List.of(), null, null, null)));
        assertEquals("no_directory", e.code());
    }

    @Test
    void passwordModeNeedsAnAdministrator() throws Exception {
        choose("web", "hardened", "password");
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}")));

        SetupException e = assertThrows(SetupException.class,
                () -> new Applier(drafts).apply(new Applier.Request(List.of(), null, null, null)));

        assertEquals("validation_failed", e.code());
        assertTrue(e.getMessage().contains("administrator"));
    }

    @Test
    void applyMarksTheDraftAppliedUntilItChanges() throws Exception {
        choose("cli", "hardened", null);
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}")));

        new Applier(drafts).apply(new Applier.Request(List.of(), null, null, null));
        assertTrue(drafts.meta().orElseThrow().applied());

        Thread.sleep(5);
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\",\"memory\":\"1g\"}}")));
        assertFalse(drafts.meta().orElseThrow().applied());
    }

    @Test
    void cliTargetGetsNoWebHostSections() throws Exception {
        choose("cli", "hardened", null);
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}"),
                "web.sandboxImages", json("{\"images\":[{\"name\":\"tools\",\"image\":\"x/y:1\",\"mode\":\"isolated\"}]}")));

        new Applier(drafts).apply(new Applier.Request(List.of(), null, null, null));

        assertFalse(MAPPER.readTree(store.resolve("settings.json").toFile()).has("web.sandboxImages"));
    }

    @Test
    void webTargetGetsSkillsInTheSkillStoreAndNoFilePaths() throws Exception {
        choose("web", "hardened", "password");
        Path skill = Files.writeString(dir.resolve("SKILL.md"), "---\nname: review\ndescription: Reviews code\n---\nRead the diff.");
        Path prompt = Files.writeString(dir.resolve("prompt.md"), "You review.");
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}"),
                "skills", json("[{\"name\":\"review\",\"path\":\"" + esc(skill) + "\"}]"),
                "agents", json("[{\"name\":\"reviewer\",\"promptFile\":\"" + esc(prompt) + "\"}]"),
                "mcpServers", json("[{\"name\":\"local\",\"command\":\"node\"},{\"name\":\"docs\",\"url\":\"https://mcp.example.com/mcp\"}]")));
        writeUser("ann", "hash-ann");

        new Applier(drafts).apply(new Applier.Request(List.of(), null, null, null));

        Path webauth = store.resolve("webauth");
        JsonNode written = MAPPER.readTree(webauth.resolve("stored-settings.json").toFile());
        assertFalse(written.has("skills"));
        assertEquals("You review.", written.at("/agents/0/prompt").asText());
        assertFalse(written.at("/agents/0").has("promptFile"));
        assertEquals(1, written.get("mcpServers").size());
        String stored = Files.readString(webauth.resolve("global-skills").resolve("review.md"));
        assertTrue(stored.contains("description: Reviews code"));
        assertTrue(stored.endsWith("Read the diff."));
        assertEquals(2, drafts.sections().get("mcpServers").size());
    }

    @Test
    void webTargetDropsInstructionFilesOnlyWhenConfirmed() throws Exception {
        choose("web", "hardened", "password");
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}"),
                "instructionFiles", json("[\"AGENTS.md\"]")));
        writeUser("ann", "hash-ann");
        Applier applier = new Applier(drafts);

        SetupException e = assertThrows(SetupException.class,
                () -> applier.apply(new Applier.Request(List.of(), null, null, null)));
        assertEquals("confirmation_required", e.code());

        applier.apply(new Applier.Request(List.of("web-paths"), null, null, null));
        assertFalse(MAPPER.readTree(store.resolve("webauth").resolve("stored-settings.json").toFile()).has("instructionFiles"));
    }

    @Test
    void sqlApplyReplacesTheStoreAndKeepsAnExport() throws Exception {
        Path file = dir.resolve("jllm.db");
        String url = "jdbc:sqlite:" + file.toAbsolutePath();
        try (org.kendar.llm.web.sql.Database db = org.kendar.llm.web.sql.Database.open(org.kendar.llm.web.sql.SqlConfig.sqliteFile(file))) {
            new org.kendar.llm.web.sql.SqlSettingsSink(db).put("oldSection", json("{\"x\":1}"));
            new org.kendar.llm.web.sql.SqlRoleRepository(db).save(new org.kendar.llm.harness.identity.Role(
                    "stale", List.of("*"), false, "ask", false, Map.of(), Map.of()));
            new org.kendar.llm.web.sql.SqlUserRepository(db).create("old", "old", "stale", "hash-old", null);
        }
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("sql", null, null), "hardened", "password",
                null, null, null, null));
        sections(Map.of("sandbox", json("{\"docker\":{\"profile\":\"hardened\"}}")));
        writeUser("ann", "hash-ann");

        JsonNode result = MAPPER.valueToTree(new Applier(drafts).apply(new Applier.Request(List.of(), url, null, null)));

        try (org.kendar.llm.web.sql.Database db = org.kendar.llm.web.sql.Database.open(org.kendar.llm.web.sql.SqlConfig.sqliteFile(file))) {
            var sink = new org.kendar.llm.web.sql.SqlSettingsSink(db).sections();
            assertFalse(sink.containsKey("oldSection"));
            assertTrue(sink.containsKey("sandbox"));
            var users = new org.kendar.llm.web.sql.SqlUserRepository(db).all().stream().map(org.kendar.llm.harness.identity.User::id).toList();
            assertEquals(List.of("ann"), users);
            assertTrue(new org.kendar.llm.web.sql.SqlRoleRepository(db).find("stale").isEmpty());
        }
        Path backup = Path.of(result.get("backup").asText());
        assertTrue(Files.readString(backup.resolve("stored-settings.json")).contains("oldSection"));
        assertTrue(Files.isRegularFile(backup.resolve("users").resolve("old.json")));
        assertEquals(url, drafts.choices().orElseThrow().store().jdbcUrl());
    }

    private static String esc(Path path) {
        return path.toString().replace("\\", "\\\\");
    }

    @Test
    void cliCannotTargetSql() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("sql", null, null), "quick", null, null, null, null, null));
        Applier applier = new Applier(drafts);

        assertThrows(SetupException.class, () -> applier.apply(new Applier.Request(List.of(), "jdbc:sqlite:x", null, null)));
    }
}
