package org.kendar.llm.setup.draft;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlSettingsSink;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DraftServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    private DraftService service() {
        return new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
    }

    private static StartRequest request(String source) {
        return new StartRequest(source, null, null, null, null, null, false);
    }

    private static JsonNode providers() throws IOException {
        return MAPPER.readTree("[{\"name\":\"openai\"}]");
    }

    @Test
    void emptyStartWritesAnEmptyDraft() {
        DraftService service = service();

        DraftMeta meta = service.start(request("empty"));

        assertEquals("empty", meta.source());
        assertEquals("empty", meta.origin());
        assertTrue(service.summary().orElseThrow().sections().isEmpty());
    }

    @Test
    void savedDraftSurvivesARestart() throws IOException {
        service().start(request("empty"));
        service().save(Map.of("providers", providers()));

        DraftSummary reloaded = service().summary().orElseThrow();

        assertEquals(java.util.List.of("providers"), reloaded.sections());
    }

    @Test
    void startFromAnotherSourceNeedsConfirmationAndKeepsTheOldDraft() throws IOException {
        DraftService service = service();
        service.start(request("empty"));
        service.save(Map.of("providers", providers()));
        writeProjectSettings("{\"defaultProvider\":\"openai\"}");

        SetupException warning = assertThrows(SetupException.class,
                () -> service.start(new StartRequest("directory", null, null, null, null, null, false)));

        assertEquals(409, warning.status());
        assertEquals(DraftService.OVERWRITE_CODE, warning.code());
        assertEquals(java.util.List.of("providers"), service.summary().orElseThrow().sections());
    }

    @Test
    void confirmedStartBacksUpThePreviousDraft() throws IOException {
        DraftService service = service();
        service.start(request("empty"));
        service.save(Map.of("providers", providers()));
        writeProjectSettings("{\"defaultProvider\":\"openai\"}");

        service.start(new StartRequest("directory", null, null, null, null, null, true));

        assertEquals(java.util.List.of("defaultProvider"), service.summary().orElseThrow().sections());
        try (Stream<Path> backups = Files.list(dir.resolve("draft").resolve("backups"))) {
            Path backup = backups.findFirst().orElseThrow();
            assertTrue(MAPPER.readTree(backup.resolve("stored-settings.json").toFile()).has("providers"));
        }
    }

    @Test
    void lastDraftLoadsWithoutWarning() {
        DraftService service = service();
        service.start(request("empty"));

        DraftMeta meta = service.start(request("last"));

        assertEquals("empty", meta.source());
    }

    @Test
    void lastDraftWithoutAnyDraftIsRejected() {
        SetupException e = assertThrows(SetupException.class, () -> service().start(request("last")));

        assertEquals(400, e.status());
    }

    @Test
    void directoryStartWithoutSettingsIsRejected() {
        SetupException e = assertThrows(SetupException.class,
                () -> service().start(new StartRequest("directory", null, null, null, null, null, false)));

        assertEquals(400, e.status());
    }

    @Test
    void directoryStartLoadsSettingsJson() throws IOException {
        writeProjectSettings("{\"defaultProvider\":\"openai\"}");

        DraftMeta meta = service().start(new StartRequest("directory", null, null, null, null, null, false));

        assertTrue(meta.origin().startsWith("directory:"));
        assertEquals(java.util.List.of("defaultProvider"), service().summary().orElseThrow().sections());
    }

    @Test
    void directoryStartReadsTheWebFileStore() throws IOException {
        Path jllm = dir.resolve("project").resolve(".jllm");
        Files.createDirectories(jllm.resolve("webauth"));
        Files.writeString(jllm.resolve("webauth").resolve("stored-settings.json"), "{\"defaultProvider\":\"openai\"}");

        service().start(new StartRequest("directory", null, jllm.toString(), null, null, null, false));

        assertEquals(java.util.List.of("defaultProvider"), service().summary().orElseThrow().sections());
    }

    @Test
    void webFileStoreIsLayeredOverCliSettings() throws IOException {
        Path jllm = dir.resolve("project").resolve(".jllm");
        Files.createDirectories(jllm.resolve("webauth"));
        Files.writeString(jllm.resolve("settings.json"), "{\"defaultProvider\":\"anthropic\",\"sandbox\":{}}");
        Files.writeString(jllm.resolve("webauth").resolve("stored-settings.json"), "{\"defaultProvider\":\"openai\"}");

        service().start(new StartRequest("directory", null, jllm.toString(), null, null, null, false));

        Map<String, JsonNode> sections = service().sections();
        assertEquals("openai", sections.get("defaultProvider").asText());
        assertTrue(sections.containsKey("sandbox"));
    }

    @Test
    void aWebauthFolderIsReadWithItsBaseConfiguration() throws IOException {
        Path webauth = dir.resolve("server").resolve("webauth");
        Files.createDirectories(webauth.resolve("config"));
        Files.writeString(webauth.resolve("config").resolve("settings.json"), "{\"defaultProvider\":\"anthropic\",\"context\":{}}");
        Files.writeString(webauth.resolve("stored-settings.json"), "{\"defaultProvider\":\"openai\"}");

        service().start(new StartRequest("directory", null, webauth.toString(), null, null, null, false));

        Map<String, JsonNode> sections = service().sections();
        assertEquals("openai", sections.get("defaultProvider").asText());
        assertTrue(sections.containsKey("context"));
    }

    @Test
    void aSourceWhoseUsersDoNotImportLeavesTheDraftAsItWas() throws IOException {
        DraftService service = service();
        service.start(request("empty"));
        service.save(Map.of("providers", providers()));
        Path webauth = dir.resolve("server").resolve("webauth");
        Files.createDirectories(webauth.resolve("users"));
        Files.writeString(webauth.resolve("stored-settings.json"), "{}");
        Files.writeString(webauth.resolve("users").resolve("Bad Id.json"), "{\"name\":\"x\",\"role\":\"admin\"}");
        Files.writeString(webauth.resolve("users").resolve("ann.json"), "{\"name\":\"ann\",\"role\":\"ghost\"}");

        assertThrows(SetupException.class,
                () -> service.start(new StartRequest("directory", null, webauth.toString(), null, null, null, true)));

        assertEquals(java.util.List.of("providers"), service.summary().orElseThrow().sections());
    }

    @Test
    void sqlStartReadsSectionsAndKeepsThePasswordOutOfTheDraft() throws IOException {
        Path file = dir.resolve("jllm.db");
        try (Database db = Database.open(SqlConfig.sqliteFile(file))) {
            new SqlSettingsSink(db).put("providers", providers());
        }
        String url = "jdbc:sqlite:" + file.toAbsolutePath();

        service().start(new StartRequest("sql", null, null, url, null, "very-secret-pw", false));

        assertEquals(java.util.List.of("providers"), service().summary().orElseThrow().sections());
        String meta = Files.readString(dir.resolve("draft").resolve("draft.json"));
        assertFalse(meta.contains("very-secret-pw"));
        assertFalse(meta.contains(url));
    }

    @Test
    void sqlStartWithMissingSqliteFileIsRejectedWithoutCreatingIt() {
        Path missing = dir.resolve("missing.db");

        SetupException e = assertThrows(SetupException.class,
                () -> service().start(new StartRequest("sql", null, null, "jdbc:sqlite:" + missing, null, null, false)));

        assertEquals(400, e.status());
        assertFalse(Files.exists(missing));
    }

    @Test
    void saveRejectsAnInvalidSectionName() {
        DraftService service = service();
        service.start(request("empty"));

        SetupException e = assertThrows(SetupException.class,
                () -> service.save(Map.of("bad name!", MAPPER.getNodeFactory().textNode("x"))));

        assertEquals(400, e.status());
    }

    @Test
    void saveWithoutADraftConflicts() {
        SetupException e = assertThrows(SetupException.class, () -> service().save(Map.of()));

        assertEquals(409, e.status());
    }

    private void writeProjectSettings(String json) throws IOException {
        Path settings = dir.resolve("project").resolve(".jllm").resolve("settings.json");
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, json);
    }

    @Test
    void theDraftFolderIsReadableByItsOwnerOnly() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        DraftStore store = new DraftStore(dir.resolve("private").resolve("draft"));
        store.createRoot();

        assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
                java.nio.file.Files.getPosixFilePermissions(store.root()));
    }
}
