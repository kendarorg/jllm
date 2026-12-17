package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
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
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, false));
        store = dir.resolve("target");
    }

    private void choose(String ui, String level, String authMode) {
        drafts.saveChoices(new WizardChoices(ui, new WizardChoices.Store("directory", store.toString()), level, authMode, null, null));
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
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", null), "hardened", "password", null, null));
        Applier applier = new Applier(drafts);

        SetupException e = assertThrows(SetupException.class,
                () -> applier.apply(new Applier.Request(List.of(), null, null, null)));
        assertEquals("no_directory", e.code());
    }

    @Test
    void cliCannotTargetSql() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("sql", null), "quick", null, null, null));
        Applier applier = new Applier(drafts);

        assertThrows(SetupException.class, () -> applier.apply(new Applier.Request(List.of(), "jdbc:sqlite:x", null, null)));
    }
}
