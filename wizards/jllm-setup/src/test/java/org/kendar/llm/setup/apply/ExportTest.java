package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.Dialect;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlRoleRepository;
import org.kendar.llm.web.sql.SqlSettingsSink;
import org.kendar.llm.web.sql.SqlUserRepository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    private DraftService preset(String id) {
        DraftService drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")),
                dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("preset", id, null, null, null, null, false));
        return drafts;
    }

    private static Map<String, String> unzip(byte[] zip) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                out.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    @Test
    void theCommandLineZipHoldsTheSettingsAndScriptsThatReadThem() throws IOException {
        Export.File file = Export.bundle(preset("cli-runjs"), null);

        assertEquals("jllm-cli.zip", file.name());
        Map<String, String> files = unzip(file.content());
        assertEquals(List.of("jllm-cli/settings.json", "jllm-cli/start-jllm-cli.sh", "jllm-cli/start-jllm-cli.ps1"),
                List.copyOf(files.keySet()));
        JsonNode settings = MAPPER.readTree(files.get("jllm-cli/settings.json"));
        assertEquals("^(?!run_js$).*", settings.at("/permissions/deny/0").asText());
        assertTrue(files.get("jllm-cli/start-jllm-cli.sh").contains("--settings \"$(dirname \"$0\")/settings.json\""));
        assertTrue(files.get("jllm-cli/start-jllm-cli.ps1").contains("--settings (Join-Path $PSScriptRoot settings.json)"));
        assertFalse(String.join("", files.values()).contains(RunCommand.BUNDLE_SETTINGS));
    }

    @Test
    void theSqliteScriptFillsAnEmptyDatabaseThatJllmOpens() throws Exception {
        Export.File file = Export.bundle(preset("web-open"), "sqlite");

        assertEquals("jllm-web-sqlite.zip", file.name());
        Map<String, String> files = unzip(file.content());
        String sql = files.get("jllm-web-sqlite/jllm-sqlite.sql");
        String sh = files.get("jllm-web-sqlite/start-jllm-web.sh");
        assertTrue(sh.contains("--jllm.store=sql"));
        assertTrue(sh.contains("--jllm.sql.seed=false"));
        String exec = sh.lines().filter(line -> line.startsWith("exec ")).findFirst().orElseThrow();
        assertFalse(exec.contains("--jllm.sql.url"), "the URL comes from JLLM_SQL_URL");
        assertTrue(sh.contains("JLLM_SQL_URL"));
        assertTrue(files.containsKey("jllm-web-sqlite/start-jllm-web.ps1"));

        String url = "jdbc:sqlite:" + dir.resolve("filled.db").toString().replace('\\', '/');
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(url); java.sql.Statement st = c.createStatement()) {
            for (String statement : statements(sql)) {
                st.executeUpdate(statement);
            }
        }
        try (Database db = Database.open(new SqlConfig(url, null, null, 1, null))) {
            Map<String, String> passwords = Map.of("admin", "admin123", "developer", "developer123", "guest", "guest123");
            List<User> users = new SqlUserRepository(db).all();
            assertEquals(3, users.size());
            for (User user : users) {
                assertTrue(PasswordHasher.verify(user.id(), passwords.get(user.id()), user.password()), user.id());
            }
            Role developer = new SqlRoleRepository(db).find("developer").orElseThrow();
            assertEquals("shared-local", developer.settings().get(Role.SANDBOX).path("kind").asText());
            assertEquals(List.of("run_js"), new SqlRoleRepository(db).find("guest").orElseThrow().tools());
            assertTrue(new SqlSettingsSink(db).sections().get("plugins").path("js").path("enabled").asBoolean());
        }
    }

    @Test
    void mysqlAndPostgresScriptsUseTheirOwnSchema() throws IOException {
        DraftService drafts = preset("web-hardened");

        String mysql = unzip(Export.bundle(drafts, "mysql").content()).get("jllm-web-mysql/jllm-mysql.sql");
        String postgres = unzip(Export.bundle(drafts, "postgres").content()).get("jllm-web-postgres/jllm-postgres.sql");

        assertTrue(mysql.contains("-- jllm-sql schema, MySQL"));
        assertTrue(postgres.contains("-- jllm-sql schema, PostgreSQL"));
        assertTrue(mysql.contains("INSERT INTO users (id, "));
        assertTrue(postgres.contains("INSERT INTO schema_version (version) VALUES ("));
        // the hardened deny rule "write_file(.*\.env)" keeps its backslash: doubled for MySQL only
        assertTrue(mysql.contains("\\\\\\\\.env"), "mysql escapes the backslash");
        assertFalse(postgres.contains("\\\\\\\\.env"));
    }

    @Test
    void literalsQuoteTextAndKeepNumbers() {
        assertEquals("NULL", Export.literal(null, Dialect.POSTGRES));
        assertEquals("42", Export.literal(42L, Dialect.MYSQL));
        assertEquals("'it''s'", Export.literal("it's", Dialect.SQLITE));
        assertEquals("'a\\b'", Export.literal("a\\b", Dialect.POSTGRES));
        assertEquals("'a\\\\b'", Export.literal("a\\b", Dialect.MYSQL));
    }

    @Test
    void anUnknownDialectIsRejected() {
        SetupException e = assertThrows(SetupException.class, () -> Export.bundle(preset("web-open"), "oracle"));
        assertEquals(400, e.status());
    }

    /** Statements end with ';' at the end of a line; lines starting with '--' are comments (as jllm reads its schema). */
    private static List<String> statements(String sql) {
        List<String> out = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : sql.split("\n", -1)) {
            if (current.isEmpty() && (line.isBlank() || line.startsWith("--"))) {
                continue;
            }
            current.append(line).append('\n');
            if (line.stripTrailing().endsWith(";")) {
                out.add(current.toString());
                current.setLength(0);
            }
        }
        return out;
    }
}
