package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.audit.AuditPlugin;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.OAuthToken;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.SpendingManager;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.web.RealHttpApp.Client;
import org.kendar.llm.web.commons.users.Permissions;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E6: a user with data in every store is exported, then deleted, and nothing with their id remains, on the file stores
 * and on SQLite. Audit records stay (they say what was deleted).
 */
class UserDeleteAllDataTest {

    private static final String ID = "zorro7";

    @TempDir
    Path home;

    @Test
    void fileStores() throws Exception {
        Path webauth = home.resolve("webauth");
        Files.createDirectories(webauth.resolve("users"));
        Files.createDirectories(webauth.resolve("permissions"));
        Files.writeString(webauth.resolve("users/admin.json"), "{\"name\":\"admin\",\"role\":\"admin\",\"credentials\":{}}");
        Files.writeString(webauth.resolve("permissions/reader.json"), "{\"tools\":[\"read_file\"],\"readOnly\":true}");
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "chats", "--jllm.store=file",
                "--jllm.webauth-dir=" + RealHttpApp.slashes(home.resolve("webauth")))) {
            run(c);
        }
        assertNoTraceInFiles();
    }

    @Test
    void sqliteStores() throws Exception {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "chats")) {
            run(c);
        }
        assertNoTraceInDatabase();
        assertNoTraceInFiles();
    }

    private void run(ConfigurableApplicationContext c) throws Exception {
        AgentHarness harness = c.getBean(AgentHarness.class);
        UserRepository users = c.getBean(UserRepository.class);
        SkillRepository skills = c.getBean(SkillRepository.class);
        SpendingManager spend = c.getBean(SpendingManager.class);
        Permissions permissions = c.getBean(Permissions.class);

        Client admin = new Client(c);
        assertEquals(200, admin.login("admin", "admin"));
        String role = null;
        for (JsonNode r : RealHttpApp.JSON.readTree(admin.send("GET", "/api/admin/roles", null).body())) {
            if (!"admin".equals(r.path("name").asText())) role = r.path("name").asText();
        }
        assertNotNull(role, "a seeded role other than admin");
        assertEquals(201, admin.send("POST", "/api/admin/users",
                "{\"id\":\"" + ID + "\",\"role\":\"" + role + "\",\"password\":\"zorro-pass-1\"}").statusCode());
        Client user = new Client(c);
        assertEquals(200, user.login(ID, "zorro-pass-1"));
        assertEquals(200, user.send("GET", "/api/me", null).statusCode());

        // data in every store
        ChatSessionData chat = harness.sessions().create("zorro chat", ID);
        var messages = RealHttpApp.JSON.createArrayNode();
        messages.add(RealHttpApp.JSON.createObjectNode().put("role", "user").put("content", "hello from " + ID));
        harness.sessions().saveMessages(chat.chatId(), messages);
        ChatSessionData other = harness.sessions().create("admin chat", "admin");
        Path work = harness.sandbox().workDir(chat.chatId());
        Files.writeString(work.resolve("upload.txt"), "uploaded by " + ID);
        skills.writeOwn(ID, "my-skill", "d", "skill body");
        permissions.instructionRepository().write(InstructionRepository.Scope.USER, ID, "note", "note of " + ID);
        var storage = harness.services().lookup(PluginStorages.class).orElseThrow().forPlugin("e6test");
        storage.put(ID, "docs", "d1", RealHttpApp.JSON.createObjectNode().put("owner", ID));
        var ownSettings = c.getBean(org.kendar.llm.harness.settings.ConfigProvider.class).pluginStorages()
                .forPlugin(org.kendar.llm.web.commons.plugins.StoredPluginValues.AREA);
        ownSettings.put(ID, "e6test", "settings", RealHttpApp.JSON.createObjectNode().put("greeting", "from " + ID));
        storage.put("admin", "docs", "d1", RealHttpApp.JSON.createObjectNode().put("keep", true));
        harness.auth().tokenStore().put(ID, "api:svc", new OAuthToken("access-" + ID, "refresh", 0, Map.of()));
        users.setSettings(ID, "{\"theme\":\"dark\"}");
        spend.add(ID, 1.5, 0);
        assertFalse(harness.auth().tokenStore().names(ID).isEmpty());

        // the export has every section
        HttpRequest req = HttpRequest.newBuilder(URI.create(admin.base + "/api/admin/users/" + ID + "/export")).build();
        HttpResponse<byte[]> zip = admin.http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, zip.statusCode());
        Set<String> names = new HashSet<>();
        try (ZipInputStream z = new ZipInputStream(new java.io.ByteArrayInputStream(zip.body()))) {
            for (var e = z.getNextEntry(); e != null; e = z.getNextEntry()) names.add(e.getName());
        }
        String cid = chat.chatId();
        for (String expected : List.of("manifest.json", "profile/user.json", "profile/settings.json",
                "chats/" + cid + "/chat.json", "chats/" + cid + "/messages.jsonl", "files/" + cid + "/upload.txt",
                "skills/my-skill/SKILL.md", "instructions/note.md", "plugin-storage/e6test/docs/d1.json", "plugin-storage/_settings/e6test/settings.json",
                "tokens/connections.json", "spend/spend.json")) {
            assertTrue(names.contains(expected), expected + " in " + names);
        }
        assertFalse(names.stream().anyMatch(n -> n.contains("password")), "no secret in the export");

        // delete
        assertEquals(204, admin.send("DELETE", "/api/admin/users/" + ID, null).statusCode());

        assertTrue(users.find(ID).isEmpty());
        assertEquals(401, user.send("GET", "/api/me", null).statusCode(), "the session is gone");
        assertTrue(harness.sessions().list(ID).isEmpty());
        assertTrue(harness.sessions().find(cid).isEmpty());
        assertFalse(Files.exists(work), "the workspace and the uploaded file");
        assertTrue(skills.own(ID).isEmpty());
        assertTrue(permissions.instructionRepository().list(InstructionRepository.Scope.USER, ID).isEmpty());
        assertTrue(storage.ids(ID, "docs").isEmpty());
        assertTrue(ownSettings.ids(ID, "e6test").isEmpty(), "their plugin settings");
        assertEquals(List.of("d1"), storage.ids("admin", "docs"), "another owner keeps their documents");
        // (reading the file token store would create the lock file of the id again: the scan below covers it)
        if (Files.exists(home.resolve("jllm.db"))) assertTrue(harness.auth().tokenStore().names(ID).isEmpty());
        assertEquals(0, spend.get(ID, "total").costUsd());
        assertTrue(harness.sessions().find(other.chatId()).isPresent(), "another user's chat stays");

        // the audit trail names every step, and is not deleted
        assertTrue(c.getBean(AuditPlugin.class).flush(Duration.ofSeconds(10)));
        String audit = admin.send("GET", "/api/admin/audit?target=" + ID, null).body();
        assertTrue(audit.contains("user.delete.data") && audit.contains("chats ok") && audit.contains("user ok"), audit);

        // a second delete is a plain 404, the steps are idempotent
        assertEquals(404, admin.send("DELETE", "/api/admin/users/" + ID, null).statusCode());
    }

    // ---- nothing with the id remains

    private void assertNoTraceInDatabase() throws Exception {
        Path db = home.resolve("jllm.db");
        assertTrue(Files.isRegularFile(db));
        List<String> found = new ArrayList<>();
        try (var con = DriverManager.getConnection("jdbc:sqlite:" + RealHttpApp.slashes(db))) {
            List<String> tables = new ArrayList<>();
            try (var rs = con.createStatement().executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
                while (rs.next()) tables.add(rs.getString(1));
            }
            for (String t : tables) {
                if (t.startsWith("sqlite_") || t.equals("audit_events")) continue; // the audit trail stays
                List<String> cols = new ArrayList<>();
                try (var rs = con.createStatement().executeQuery("PRAGMA table_info(" + t + ")")) {
                    while (rs.next()) cols.add(rs.getString("name"));
                }
                String where = String.join(" OR ", cols.stream().map(col -> "CAST(\"" + col + "\" AS TEXT) LIKE '%" + ID + "%'").toList());
                try (var rs = con.createStatement().executeQuery("SELECT COUNT(*) FROM " + t + " WHERE " + where)) {
                    if (rs.next() && rs.getInt(1) > 0) found.add(t + ": " + rs.getInt(1));
                }
            }
        }
        assertTrue(found.isEmpty(), "rows with the user id remain: " + found);
    }

    private void assertNoTraceInFiles() throws Exception {
        byte[] needle = ID.getBytes(StandardCharsets.UTF_8);
        List<String> found = new ArrayList<>();
        try (Stream<Path> s = Files.walk(home)) {
            for (Path p : s.toList()) {
                String rel = home.relativize(p).toString().replace('\\', '/');
                if (rel.contains("audit") || rel.endsWith(".db") || rel.endsWith(".db-wal") || rel.endsWith(".db-shm")
                        || rel.endsWith(".db-journal")) continue;
                if (rel.endsWith(".lock")) { // lock files hold no data and are mandatory-locked on Windows
                    if (rel.contains(ID)) found.add("name " + rel);
                    continue;
                } // the audit trail stays; the database has its own check
                if (rel.contains(ID)) found.add("name " + rel);
                if (Files.isRegularFile(p) && indexOf(Files.readAllBytes(p), needle) >= 0) found.add("content " + rel);
            }
        }
        assertTrue(found.isEmpty(), "files with the user id remain: " + found);
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
