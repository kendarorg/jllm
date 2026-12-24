package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.audit.AuditPlugin;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.OAuthToken;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.plugin.PluginStorages;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.settings.ConfigProvider;
import org.kendar.llm.harness.settings.InstructionRepository;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.web.RealHttpApp.Client;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.commons.plugins.StoredPluginValues;
import org.kendar.llm.web.commons.users.Permissions;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E1: a populated instance is backed up through the admin API (streamed zip with settings, users, roles, skills, plugin
 * storage, secrets, chats and files) and restored into an empty instance of the same store kind (file, SQLite), then
 * compared item by item and by a second dry run that must find nothing to change. Refusals (store kind mismatch,
 * corruption, wrong passphrase, missing confirmation) leave the target as it was. No LLM, no Docker.
 */
class BackupRestoreTest {

    private static final String PASSPHRASE = "correct horse battery";

    @TempDir
    Path tmp;

    /** Extra start arguments of the SQL store of the instance of that name (a database of its own); none: the SQLite file of the home. */
    java.util.function.Function<String, String[]> sqlArgs = name -> new String[0];

    /** A running instance and its home. */
    private record Instance(ConfigurableApplicationContext ctx, Path home, Client admin) implements AutoCloseable {
        @Override
        public void close() {
            ctx.close();
        }
    }

    private Instance start(String name, String kind, String adminPassword) throws Exception {
        Path home = tmp.resolve(name);
        Files.createDirectories(home);
        ConfigurableApplicationContext c;
        if (kind.equals("file")) {
            Path webauth = home.resolve("webauth");
            Files.createDirectories(webauth.resolve("users"));
            Files.createDirectories(webauth.resolve("permissions"));
            Files.writeString(webauth.resolve("users/admin.json"), "{\"name\":\"admin\",\"role\":\"admin\",\"credentials\":{}}");
            c = RealHttpApp.start(home, "chats", "--jllm.store=file", "--jllm.webauth-dir=" + RealHttpApp.slashes(webauth));
        } else {
            c = RealHttpApp.start(home, "chats", sqlArgs.apply(name));
        }
        Client admin = new Client(c);
        assertEquals(200, admin.login("admin", adminPassword), "admin sign-in on " + name);
        return new Instance(c, home, admin);
    }

    // ---- the populated source

    private static String populate(Instance in) throws Exception {
        ConfigurableApplicationContext c = in.ctx();
        AgentHarness harness = c.getBean(AgentHarness.class);
        UserRepository users = c.getBean(UserRepository.class);
        SkillRepository skills = c.getBean(SkillRepository.class);
        Permissions permissions = c.getBean(Permissions.class);
        SettingsSink sink = c.getBean(SettingsSink.class);
        var config = (org.kendar.llm.harness.settings.VirtualConfigProvider) c.getBean(ConfigProvider.class);

        var customSetting = RealHttpApp.JSON.createObjectNode().put("anything", "a role setting the backup does not know").put("n", 7);
        permissions.save(new Role("auditor", List.of("read_file", "grep"), true, "ask", false, Map.of(),
                Map.of("custom-key", customSetting)));
        users.create("alice", "Alice A", "auditor", PasswordHasher.hash("alice-password-1"), "alice@example.com");
        users.setSettings("alice", "{\"theme\":\"dark\"}");
        users.setDisabledTools("alice", List.of("bash"));
        users.setPassword("admin", PasswordHasher.hash("source-admin-pass-1"));
        skills.writeGlobal("global-skill", "a global skill", "global body");
        skills.writeOwn("alice", "alice-skill", "mine", "alice body");
        permissions.instructionRepository().write(InstructionRepository.Scope.GLOBAL, "", "house-rules", "be brief");
        permissions.instructionRepository().write(InstructionRepository.Scope.USER, "alice", "note", "alice note");
        sink.put("web.backupTest", RealHttpApp.JSON.createObjectNode().put("kept", true));
        var doc = ((com.fasterxml.jackson.databind.node.ObjectNode) config.settingsDocument().deepCopy());
        doc.put("defaultProvider", "ollama");
        config.putSettings(doc);
        var storage = harness.services().lookup(PluginStorages.class).orElseThrow().forPlugin("e1test");
        storage.put("alice", "docs", "d1", RealHttpApp.JSON.createObjectNode().put("owner", "alice"));
        storage.put(org.kendar.llm.harness.plugin.PluginStorage.GLOBAL, "docs", "g1", RealHttpApp.JSON.createObjectNode().put("shared", true));
        sink.put(StoredPluginValues.SECTION, RealHttpApp.JSON.readTree("{\"absent\":{\"settings\":{\"a\":1}}}"));
        sink.put(StoredPluginValues.HOST_SECTION, RealHttpApp.JSON.readTree("{\"locks\":{\"absent\":[\"b\"]},"
                + "\"roles\":{\"auditor\":{\"absent\":{\"a\":2}}},\"roleOrder\":[\"auditor\"]}"));
        config.pluginStorages().forPlugin(StoredPluginValues.AREA).put("alice", "absent", "settings",
                RealHttpApp.JSON.createObjectNode().put("b", 3));
        harness.auth().tokenStore().put("alice", "api:svc", new OAuthToken("access-token-SECRET", "refresh-SECRET", 12345, Map.of("scope", "x")));

        ChatSessionData chat = harness.sessions().create("alice chat", "alice");
        ArrayNode messages = RealHttpApp.JSON.createArrayNode();
        messages.add(RealHttpApp.JSON.createObjectNode().put("role", "user").put("content", "hello from alice"));
        messages.add(RealHttpApp.JSON.createObjectNode().put("role", "assistant").put("content", "hello back"));
        harness.sessions().saveMessages(chat.chatId(), messages);
        harness.stateStore().save(chat.chatId(), "todos", RealHttpApp.JSON.createObjectNode().put("item", "write the report"));
        harness.subAgentRuns().record(new org.kendar.llm.harness.session.SubAgentRunData("run-1", chat.chatId(), "tu-1", "investigate", "",
                "found it", "ok", 1, 2, 3, 4, java.time.Instant.parse("2026-01-02T03:04:05Z")));
        Path work = harness.sandbox().chatStorage(chat.chatId());
        Files.createDirectories(work.resolve("sub"));
        Files.writeString(work.resolve("upload.txt"), "uploaded by alice");
        Files.writeString(work.resolve("sub/deep.txt"), "deep file");
        return chat.chatId();
    }

    private static byte[] downloadBackup(Client admin, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(admin.base + "/api/admin/backup")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<byte[]> r = admin.http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, r.statusCode(), new String(r.body(), StandardCharsets.UTF_8));
        assertEquals("application/zip", r.headers().firstValue("Content-Type").orElse(""));
        return r.body();
    }

    private static JsonNode upload(Client admin, Path zip, String query, String passphrase) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(admin.base + "/api/admin/restore/validate" + query))
                .header("Content-Type", "application/zip").POST(HttpRequest.BodyPublishers.ofFile(zip));
        if (passphrase != null) b.header("X-Backup-Passphrase", passphrase);
        HttpResponse<String> r = admin.http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
        return RealHttpApp.JSON.readTree(r.body());
    }

    private static void assertNothingToChange(JsonNode report) {
        for (JsonNode s : report.path("sections")) {
            assertEquals(0, s.path("added").asInt(), "added in " + s);
            assertEquals(0, s.path("replaced").asInt(), "replaced in " + s);
            assertEquals(0, s.path("removed").asInt(), "removed in " + s);
        }
    }

    private static JsonNode awaitTask(Client admin, String id) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < end) {
            JsonNode t = RealHttpApp.JSON.readTree(admin.send("GET", "/api/admin/restore/" + id, null).body());
            if (!"RUNNING".equals(t.path("state").asText())) return t;
            Thread.sleep(200);
        }
        fail("the restore did not finish");
        return null;
    }

    // ---- the round trip

    @ParameterizedTest
    @ValueSource(strings = {"file", "sqlite"})
    void aPopulatedInstanceRestoresIntoAnEmptyOneOfTheSameKind(String kind) throws Exception {
        roundTrip(kind);
    }

    /** The scenario, also run by the PostgreSQL and MySQL container tests (they set {@link #tmp} and {@link #sqlArgs}). */
    void roundTrip(String kind) throws Exception {
        Path archive = tmp.resolve("backup.zip");
        String chatId;
        try (Instance src = start("src", kind, "admin")) {
            chatId = populate(src);
            byte[] zip = downloadBackup(src.admin(), "{\"includeChats\":true,\"includeFiles\":true,\"includeSecrets\":true,"
                    + "\"passphrase\":\"" + PASSPHRASE + "\"}");
            Files.write(archive, zip);
            // nothing readable of the tokens in the archive, and the contents are what the design says
            assertFalse(new String(zip, StandardCharsets.ISO_8859_1).contains("access-token-SECRET"));
            Set<String> names = new HashSet<>();
            try (ZipFile z = new ZipFile(archive.toFile())) {
                z.stream().forEach(e -> names.add(e.getName()));
            }
            for (String n : List.of("manifest.json", "settings.json", "agents.json", "instructions.json", "roles.json", "users.json",
                    "plugin-storage.json", "secrets.enc", "skills/global/global-skill.json", "skills/user/alice/alice-skill.json",
                    "chats/" + chatId + "/chat.json", "chats/" + chatId + "/messages.jsonl", "chat-state/" + chatId + "/runs.json",
                    "chat-state/" + chatId + "/state/todos.json", "files/chats/" + chatId + "/upload.txt",
                    "files/chats/" + chatId + "/sub/deep.txt")) {
                assertTrue(names.contains(n), n + " in " + names);
            }
            assertFalse(names.stream().anyMatch(n -> n.contains(".jllm")), "no internal history folder among the files");
            // the dry run against the very instance it was taken from finds nothing to change
            JsonNode self = upload(src.admin(), archive, "?mode=replace", PASSPHRASE);
            assertTrue(self.path("report").path("ok").asBoolean(), self.toString());
            assertEquals(kind.equals("file") ? "file" : "sql", self.path("report").path("archiveStoreKind").asText());
            assertEquals(9, self.path("report").path("sections").size(), "every section was compared: " + self);
            assertNothingToChange(self.path("report"));
            // the audit trail knows the backup
            assertTrue(src.ctx().getBean(AuditPlugin.class).flush(Duration.ofSeconds(10)));
            assertTrue(src.admin().send("GET", "/api/admin/audit?target=download", null).body().contains("backup.create"));
            // a backup kept on the server, listed, downloadable, and removed
            HttpResponse<String> kept = src.admin().send("POST", "/api/admin/backups", "{}");
            assertEquals(201, kept.statusCode(), kept.body());
            String id = RealHttpApp.JSON.readTree(kept.body()).path("id").asText();
            assertTrue(id.startsWith("backup-"), id);
            assertTrue(src.admin().send("GET", "/api/admin/backups", null).body().contains(id));
            assertEquals(200, src.admin().http.send(HttpRequest.newBuilder(URI.create(src.admin().base + "/api/admin/backups/" + id)).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).statusCode());
            assertEquals(204, src.admin().send("DELETE", "/api/admin/backups/" + id, null).statusCode());
            assertEquals(404, src.admin().send("DELETE", "/api/admin/backups/" + id, null).statusCode());
        }

        try (Instance dst = start("dst", kind, "admin")) {
            Client admin = dst.admin();
            assertTrue(dst.ctx().getBean(UserRepository.class).find("alice").isEmpty(), "the target starts empty");

            JsonNode validated = upload(admin, archive, "?mode=replace", PASSPHRASE);
            JsonNode report = validated.path("report");
            assertTrue(report.path("ok").asBoolean(), report.toString());
            assertTrue(report.path("filesBytes").asLong() > 0, "the size of the files is in the dry run");
            int added = 0;
            for (JsonNode s : report.path("sections")) added += s.path("added").asInt();
            assertTrue(added > 0, "the dry run says what would be added: " + report);
            assertTrue(dst.ctx().getBean(UserRepository.class).find("alice").isEmpty(), "a dry run writes nothing");

            // typed confirmation
            assertEquals(400, admin.send("POST", "/api/admin/restore", "{\"source\":\"" + validated.path("source").asText() + "\"}").statusCode());

            HttpResponse<String> started = admin.send("POST", "/api/admin/restore", "{\"source\":\"" + validated.path("source").asText()
                    + "\",\"mode\":\"replace\",\"leaveMaintenance\":true,\"passphrase\":\"" + PASSPHRASE + "\",\"confirm\":\"RESTORE\"}");
            assertEquals(202, started.statusCode(), started.body());
            JsonNode task = awaitTask(admin, RealHttpApp.JSON.readTree(started.body()).path("id").asText());
            assertEquals("DONE", task.path("state").asText(), task.toString());
            assertTrue(task.has("rollbackPoint"));
            assertEquals("OFF", RealHttpApp.JSON.readTree(admin.send("GET", "/api/maintenance", null).body()).path("mode").asText());

            // item by item
            ConfigurableApplicationContext c = dst.ctx();
            AgentHarness harness = c.getBean(AgentHarness.class);
            UserRepository users = c.getBean(UserRepository.class);
            var alice = users.find("alice").orElseThrow();
            assertEquals("auditor", alice.role());
            assertEquals("Alice A", alice.name());
            assertEquals("alice@example.com", alice.email());
            assertEquals(List.of("bash"), alice.disabledTools());
            assertTrue(PasswordHasher.verify("alice", "alice-password-1", alice.password()), "the password hash came across");
            Role auditor = c.getBean(Permissions.class).role("auditor").orElseThrow();
            assertEquals(List.of("read_file", "grep"), auditor.tools());
            assertTrue(auditor.readOnly());
            assertEquals(7, auditor.setting("custom-key").path("n").asInt(), "a role setting the backup does not know survives");
            assertTrue(c.getBean(SkillRepository.class).findGlobal("global-skill").isPresent());
            assertEquals("alice body", c.getBean(SkillRepository.class).findOwn("alice", "alice-skill").orElseThrow().content());
            assertEquals("be brief", c.getBean(Permissions.class).instructionRepository()
                    .find(InstructionRepository.Scope.GLOBAL, "", "house-rules").orElseThrow().content());
            assertTrue(c.getBean(SettingsSink.class).get("web.backupTest").orElseThrow().path("kept").asBoolean());
            var storage = harness.services().lookup(PluginStorages.class).orElseThrow().forPlugin("e1test");
            assertEquals("alice", storage.get("alice", "docs", "d1").orElseThrow().path("owner").asText());
            assertTrue(storage.get(org.kendar.llm.harness.plugin.PluginStorage.GLOBAL, "docs", "g1").isPresent());
            SettingsSink stored = c.getBean(SettingsSink.class);
            assertEquals(1, stored.get(StoredPluginValues.SECTION).orElseThrow().at("/absent/settings/a").asInt());
            JsonNode roles = stored.get(StoredPluginValues.HOST_SECTION).orElseThrow();
            assertEquals(2, roles.at("/roles/auditor/absent/a").asInt());
            assertEquals("b", roles.at("/locks/absent/0").asText());
            assertEquals(3, c.getBean(ConfigProvider.class).pluginStorages().forPlugin(StoredPluginValues.AREA)
                    .get("alice", "absent", "settings").orElseThrow().path("b").asInt(), "the settings of a user");
            OAuthToken token = harness.auth().tokenStore().get("alice", "api:svc").orElseThrow();
            assertEquals("access-token-SECRET", token.access());
            assertEquals("refresh-SECRET", token.refresh());
            ChatSessionData chat = harness.sessions().find(chatId).orElseThrow();
            assertEquals("alice chat", chat.title());
            assertEquals("alice", chat.principal());
            assertEquals(2, harness.sessions().messages(chat).size());
            assertEquals("write the report", harness.stateStore().load(chatId, "todos").path("item").asText(), "the chat state came across");
            assertEquals("found it", harness.subAgentRuns().list(chatId).get(0).answer(), "the sub-agent runs came across");
            assertEquals("hello from alice", harness.sessions().messages(chat).get(0).path("content").asText());
            Path work = harness.sandbox().chatStorage(chatId);
            assertEquals("uploaded by alice", Files.readString(work.resolve("upload.txt")));
            assertEquals("deep file", Files.readString(work.resolve("sub/deep.txt")));
            assertTrue(users.find("admin").isPresent());

            // the restored admin password works, and a second dry run finds nothing left to change
            Client again = new Client(c);
            assertEquals(200, again.login("admin", "source-admin-pass-1"));
            assertEquals(200, new Client(c).login("alice", "alice-password-1"), "a restored user signs in with their old password");
            JsonNode after = upload(again, archive, "?mode=replace", PASSPHRASE);
            assertNothingToChange(after.path("report"));

            // the rollback point and the audit trail
            String list = again.send("GET", "/api/admin/backups", null).body();
            assertTrue(list.contains("pre-restore-"), list);
            assertTrue(c.getBean(AuditPlugin.class).flush(Duration.ofSeconds(10)));
            String audit = again.send("GET", "/api/admin/audit?limit=200", null).body();
            for (String action : List.of("restore.validate", "restore.start", "restore.done", "maintenance.enter", "backup.create")) {
                assertTrue(audit.contains(action), action + " in the audit trail: " + audit);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sqlite"})
    void aRestoreUndoesChangesMadeAfterTheBackup(String kind) throws Exception {
        restoreOverChanges(kind);
    }

    /**
     * The same instance is backed up, changed (rows deleted, edited and added, files rewritten) and restored in mode
     * {@code replace}: the data is what it was, the extra rows are gone, and a new backup has the same checksum for
     * every entry as the first one. Also run on PostgreSQL and MySQL.
     */
    void restoreOverChanges(String kind) throws Exception {
        String options = "{\"includeChats\":true,\"includeFiles\":true,\"includeSecrets\":true,\"passphrase\":\"" + PASSPHRASE + "\"}";
        try (Instance in = start("src", kind, "admin")) {
            String chatId = populate(in);
            Path archive = tmp.resolve("before.zip");
            Files.write(archive, downloadBackup(in.admin(), options));
            Map<String, String> before = checksums(archive);

            // change everything the backup holds
            ConfigurableApplicationContext c = in.ctx();
            AgentHarness harness = c.getBean(AgentHarness.class);
            UserRepository users = c.getBean(UserRepository.class);
            Permissions permissions = c.getBean(Permissions.class);
            SkillRepository skills = c.getBean(SkillRepository.class);
            var storage = harness.services().lookup(PluginStorages.class).orElseThrow().forPlugin("e1test");
            Path work = harness.sandbox().chatStorage(chatId);
            Files.writeString(work.resolve("upload.txt"), "changed after the backup");
            Files.delete(work.resolve("sub/deep.txt"));
            Files.writeString(work.resolve("extra.txt"), "not in the backup");
            harness.sessions().delete(chatId);
            assertTrue(users.delete("alice"));
            users.create("mallory", "Mallory", "auditor", PasswordHasher.hash("mallory-password-1"), "mallory@example.com");
            permissions.save(new Role("auditor", List.of("bash"), false, "ask", false, Map.of(), Map.of()));
            permissions.save(new Role("intruders", List.of("bash"), false, "ask", false, Map.of(), Map.of()));
            skills.writeGlobal("global-skill", "a global skill", "changed body");
            skills.writeGlobal("extra-skill", "added later", "extra");
            c.getBean(SettingsSink.class).put("web.backupTest", RealHttpApp.JSON.createObjectNode().put("kept", false));
            storage.delete("alice", "docs", "d1");
            storage.put(org.kendar.llm.harness.plugin.PluginStorage.GLOBAL, "docs", "g2", RealHttpApp.JSON.createObjectNode().put("extra", true));
            harness.auth().tokenStore().remove("alice", "api:svc");

            Client admin = in.admin();
            JsonNode validated = upload(admin, archive, "?mode=replace", PASSPHRASE);
            JsonNode report = validated.path("report");
            assertTrue(report.path("ok").asBoolean(), report.toString());
            int added = 0, replaced = 0, removed = 0;
            for (JsonNode s : report.path("sections")) {
                added += s.path("added").asInt();
                replaced += s.path("replaced").asInt();
                removed += s.path("removed").asInt();
            }
            assertTrue(added > 0 && replaced > 0 && removed > 0, "the dry run sees the additions, edits and removals: " + report);
            assertTrue(users.find("alice").isEmpty(), "a dry run writes nothing");
            assertTrue(users.find("mallory").isPresent(), "a dry run writes nothing");

            HttpResponse<String> started = admin.send("POST", "/api/admin/restore", "{\"source\":\"" + validated.path("source").asText()
                    + "\",\"mode\":\"replace\",\"leaveMaintenance\":true,\"passphrase\":\"" + PASSPHRASE + "\",\"confirm\":\"RESTORE\"}");
            assertEquals(202, started.statusCode(), started.body());
            JsonNode task = awaitTask(admin, RealHttpApp.JSON.readTree(started.body()).path("id").asText());
            assertEquals("DONE", task.path("state").asText(), task.toString());

            // as it was at the backup
            assertEquals("Alice A", users.find("alice").orElseThrow().name());
            assertTrue(users.find("mallory").isEmpty(), "a user added after the backup is removed by replace");
            assertEquals(List.of("read_file", "grep"), permissions.role("auditor").orElseThrow().tools());
            assertTrue(permissions.role("intruders").isEmpty(), "a role added after the backup is removed by replace");
            assertEquals("global body", skills.findGlobal("global-skill").orElseThrow().content());
            assertTrue(skills.findGlobal("extra-skill").isEmpty());
            assertTrue(c.getBean(SettingsSink.class).get("web.backupTest").orElseThrow().path("kept").asBoolean());
            assertEquals("alice", storage.get("alice", "docs", "d1").orElseThrow().path("owner").asText());
            assertTrue(storage.get(org.kendar.llm.harness.plugin.PluginStorage.GLOBAL, "docs", "g2").isEmpty());
            assertEquals("access-token-SECRET", harness.auth().tokenStore().get("alice", "api:svc").orElseThrow().access());
            ChatSessionData chat = harness.sessions().find(chatId).orElseThrow();
            assertEquals("hello back", harness.sessions().messages(chat).get(1).path("content").asText());
            work = harness.sandbox().chatStorage(chatId);
            assertEquals("uploaded by alice", Files.readString(work.resolve("upload.txt")));
            assertEquals("deep file", Files.readString(work.resolve("sub/deep.txt")));
            assertFalse(Files.exists(work.resolve("extra.txt")), "a file added after the backup is removed by replace");
            assertEquals(200, new Client(c).login("alice", "alice-password-1"));

            // nothing left to change, and a new backup holds the same bytes entry by entry
            assertNothingToChange(upload(admin, archive, "?mode=replace", PASSPHRASE).path("report"));
            Path again = tmp.resolve("after.zip");
            Files.write(again, downloadBackup(admin, options));
            Map<String, String> after = checksums(again);
            // the secrets are encrypted with a fresh salt and nonce each time: compared by the dry run above instead
            before.remove("secrets.enc");
            after.remove("secrets.enc");
            assertEquals(before, after, "the checksums of the entries round-trip");
        }
    }

    /** The checksums the manifest lists, after checking that each one matches its entry. */
    private static Map<String, String> checksums(Path zip) throws Exception {
        try (ZipFile z = new ZipFile(zip.toFile())) {
            JsonNode sha = RealHttpApp.JSON.readTree(z.getInputStream(z.getEntry("manifest.json")).readAllBytes()).path("sha256");
            Map<String, String> out = new java.util.TreeMap<>();
            sha.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
            for (var e : java.util.Collections.list(z.entries())) {
                if (e.getName().equals("manifest.json") || e.isDirectory()) continue;
                String actual = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest(z.getInputStream(e).readAllBytes()));
                assertEquals(out.get(e.getName()), actual, "the manifest checksum of " + e.getName());
            }
            return out;
        }
    }

    // ---- refusals leave the target alone

    @Test
    void refusalsLeaveTheTargetUnchanged() throws Exception {
        refusals("sqlite");
    }

    /** Wrong passphrase, a corrupted entry, not an archive: refused and nothing written; also run on PostgreSQL and MySQL. */
    void refusals(String kind) throws Exception {
        Path archive = tmp.resolve("backup.zip");
        try (Instance src = start("src", kind, "admin")) {
            populate(src);
            Files.write(archive, downloadBackup(src.admin(), "{\"includeChats\":true,\"includeFiles\":true,\"includeSecrets\":true,"
                    + "\"passphrase\":\"" + PASSPHRASE + "\"}"));
        }
        try (Instance dst = start("dst", kind, "admin")) {
            UserRepository users = dst.ctx().getBean(UserRepository.class);
            Client admin = dst.admin();
            int before = users.all().size();

            // wrong passphrase: refused in the dry run, nothing written, never in maintenance
            JsonNode wrong = upload(admin, archive, "?mode=replace", "not the passphrase");
            assertFalse(wrong.path("report").path("ok").asBoolean());
            assertTrue(wrong.path("report").path("errors").toString().contains("passphrase"), wrong.toString());
            HttpResponse<String> refused = admin.send("POST", "/api/admin/restore", "{\"source\":\"" + wrong.path("source").asText()
                    + "\",\"passphrase\":\"not the passphrase\",\"confirm\":\"RESTORE\"}");
            assertEquals(422, refused.statusCode(), refused.body());
            assertEquals("OFF", RealHttpApp.JSON.readTree(admin.send("GET", "/api/maintenance", null).body()).path("mode").asText());
            assertEquals(before, users.all().size());
            assertTrue(users.find("alice").isEmpty());

            // skipping the secrets needs no passphrase
            JsonNode skipped = upload(admin, archive, "?mode=replace&skip=secrets", null);
            assertTrue(skipped.path("report").path("ok").asBoolean(), skipped.toString());

            // a corrupted archive: one byte of an entry changed
            Path corrupt = tmp.resolve("corrupt.zip");
            byte[] bad = rewriteEntry(archive, "users.json", s -> s.replace("Alice A", "Alice B"));
            Files.write(corrupt, bad);
            JsonNode c = upload(admin, corrupt, "?mode=replace&skip=secrets", null);
            assertFalse(c.path("report").path("ok").asBoolean());
            assertTrue(c.path("report").path("errors").toString().contains("Checksum mismatch"), c.toString());
            assertEquals(422, admin.send("POST", "/api/admin/restore", "{\"source\":\"" + c.path("source").asText()
                    + "\",\"confirm\":\"RESTORE\"}").statusCode());

            // not an archive at all
            Path junk = tmp.resolve("junk.zip");
            Files.writeString(junk, "this is not a zip");
            assertFalse(upload(admin, junk, "", null).path("report").path("ok").asBoolean());

            assertEquals(before, users.all().size(), "nothing was written");
            assertTrue(users.find("alice").isEmpty());
        }
    }

    @Test
    void aFailureMidwayRollsBackAndStaysInMaintenance() throws Exception {
        failureRollsBack("sqlite");
    }

    /** A restore that fails after a section was written is undone from the rollback point; also run on PostgreSQL and MySQL. */
    void failureRollsBack(String kind) throws Exception {
        Path archive = tmp.resolve("backup.zip");
        try (Instance src = start("src", kind, "admin")) {
            populate(src);
            Files.write(archive, downloadBackup(src.admin(), "{}"));
        }
        // valid checksums, but a credential that is not an env reference: the dry run reads it, the user store refuses it
        Path trap = tmp.resolve("trap.zip");
        Files.write(trap, rewriteValid(archive, "users.json", s -> s.replace("\"credentials\" : { }", "\"credentials\" : {\"src\":{\"Authorization\":\"plain-secret\"}}")));
        try (Instance dst = start("dst", kind, "admin")) {
            UserRepository users = dst.ctx().getBean(UserRepository.class);
            var roles = dst.ctx().getBean(Permissions.class);
            Client admin = dst.admin();
            int usersBefore = users.all().size();
            int rolesBefore = roles.roles().size();
            JsonNode v = upload(admin, trap, "?mode=replace", null);
            assertTrue(v.path("report").path("ok").asBoolean(), "the dry run cannot see this one: " + v);
            HttpResponse<String> started = admin.send("POST", "/api/admin/restore", "{\"source\":\"" + v.path("source").asText()
                    + "\",\"leaveMaintenance\":true,\"confirm\":\"RESTORE\"}");
            assertEquals(202, started.statusCode(), started.body());
            JsonNode task = awaitTask(admin, RealHttpApp.JSON.readTree(started.body()).path("id").asText());
            assertEquals("ROLLED_BACK", task.path("state").asText(), task.toString());
            assertTrue(task.path("message").asText().contains("rolled back"), task.toString());
            // as it was: the auditor role of the archive is gone again, no alice, the old admin password, the flag still on
            assertEquals(usersBefore, users.all().size());
            assertEquals(rolesBefore, roles.roles().size());
            assertTrue(roles.role("auditor").isEmpty(), "the role the failed restore had already written was rolled back");
            assertTrue(users.find("alice").isEmpty());
            assertEquals("ON", RealHttpApp.JSON.readTree(admin.send("GET", "/api/admin/maintenance", null).body()).path("mode").asText(),
                    "maintenance is never left after a failure");
            assertEquals(200, new Client(dst.ctx()).login("admin", "admin"));
            assertTrue(admin.send("GET", "/api/admin/backups", null).body().contains("pre-restore-"));
            assertEquals(200, admin.send("PUT", "/api/admin/maintenance", "{\"mode\":\"off\"}").statusCode());
        }
    }

    @Test
    void anArchiveOfAnotherStoreKindIsRefused() throws Exception {
        Path archive = tmp.resolve("file.zip");
        try (Instance src = start("src", "file", "admin")) {
            populate(src);
            Files.write(archive, downloadBackup(src.admin(), "{\"sections\":[\"settings\",\"roles\",\"users\"]}"));
        }
        try (Instance dst = start("dst", "sqlite", "admin")) {
            JsonNode r = upload(dst.admin(), archive, "?mode=replace", null).path("report");
            assertFalse(r.path("ok").asBoolean(), r.toString());
            assertEquals("file", r.path("archiveStoreKind").asText());
            assertEquals("sql", r.path("storeKind").asText());
            assertTrue(r.path("errors").toString().contains("store kind"), r.toString());
        }
        Path sqlArchive = tmp.resolve("sql.zip");
        try (Instance src = start("src2", "sqlite", "admin")) {
            Files.write(sqlArchive, downloadBackup(src.admin(), "{\"sections\":[\"roles\",\"users\"]}"));
        }
        try (Instance dst = start("dst2", "file", "admin")) {
            JsonNode r = upload(dst.admin(), sqlArchive, "?mode=replace", null).path("report");
            assertFalse(r.path("ok").asBoolean(), r.toString());
            assertTrue(r.path("errors").toString().contains("store kind"), r.toString());
        }
    }

    // ---- whole-archive encryption (option encryptArchive)

    @Test
    void anEncryptedArchiveRoundTripsAndRefusesWrongPassphraseAndTampering() throws Exception {
        Path archive = tmp.resolve("encrypted.bin");
        try (Instance src = start("src", "sqlite", "admin")) {
            populate(src);
            HttpRequest noPass = HttpRequest.newBuilder(URI.create(src.admin().base + "/api/admin/backup")).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"encryptArchive\":true}")).build();
            assertEquals(400, src.admin().http.send(noPass, HttpResponse.BodyHandlers.ofString()).statusCode(), "needs a passphrase");
            byte[] enc = downloadBackup(src.admin(), "{\"includeChats\":true,\"includeFiles\":true,\"encryptArchive\":true,"
                    + "\"passphrase\":\"" + PASSPHRASE + "\"}");
            Files.write(archive, enc);
            assertEquals("JLA1", new String(enc, 0, 4, StandardCharsets.ISO_8859_1), "not a zip: encrypted from the first byte");
            assertFalse(new String(enc, StandardCharsets.ISO_8859_1).contains("alice"), "nothing readable in the archive");
        }
        try (Instance dst = start("dst", "sqlite", "admin")) {
            UserRepository users = dst.ctx().getBean(UserRepository.class);
            Client admin = dst.admin();

            JsonNode none = upload(admin, archive, "?mode=replace", null);
            assertFalse(none.path("report").path("ok").asBoolean());
            assertTrue(none.path("report").path("encrypted").asBoolean(), "the report tells the archive is encrypted: ask for the passphrase");
            assertTrue(none.path("report").path("errors").toString().contains("passphrase"), none.toString());

            JsonNode wrong = upload(admin, archive, "?mode=replace", "not the passphrase");
            assertFalse(wrong.path("report").path("ok").asBoolean());
            assertTrue(wrong.path("report").path("errors").toString().contains("passphrase"), wrong.toString());
            assertEquals(422, admin.send("POST", "/api/admin/restore", "{\"source\":\"" + wrong.path("source").asText()
                    + "\",\"passphrase\":\"not the passphrase\",\"confirm\":\"RESTORE\"}").statusCode());

            byte[] bytes = Files.readAllBytes(archive);
            bytes[bytes.length / 2] ^= 1;
            Path tampered = tmp.resolve("tampered.bin");
            Files.write(tampered, bytes);
            JsonNode t = upload(admin, tampered, "?mode=replace", PASSPHRASE);
            assertFalse(t.path("report").path("ok").asBoolean(), t.toString());
            assertTrue(users.find("alice").isEmpty(), "nothing was written by the refusals");
            assertEquals("OFF", RealHttpApp.JSON.readTree(admin.send("GET", "/api/maintenance", null).body()).path("mode").asText());

            JsonNode ok = upload(admin, archive, "?mode=replace", PASSPHRASE);
            assertTrue(ok.path("report").path("ok").asBoolean(), ok.toString());
            assertTrue(users.find("alice").isEmpty(), "a dry run writes nothing");
            HttpResponse<String> started = admin.send("POST", "/api/admin/restore", "{\"source\":\"" + ok.path("source").asText()
                    + "\",\"mode\":\"replace\",\"leaveMaintenance\":true,\"passphrase\":\"" + PASSPHRASE + "\",\"confirm\":\"RESTORE\"}");
            assertEquals(202, started.statusCode(), started.body());
            JsonNode task = awaitTask(admin, RealHttpApp.JSON.readTree(started.body()).path("id").asText());
            assertEquals("DONE", task.path("state").asText(), task.toString());
            assertEquals("Alice A", users.find("alice").orElseThrow().name());
        }
    }

    @Test
    void secretsNeedAPassphraseAndAreAbsentByDefault() throws Exception {
        try (Instance src = start("src", "sqlite", "admin")) {
            populate(src);
            HttpRequest req = HttpRequest.newBuilder(URI.create(src.admin().base + "/api/admin/backup")).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"includeSecrets\":true}")).build();
            assertEquals(400, src.admin().http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
            byte[] plain = downloadBackup(src.admin(), "{\"includeChats\":true}");
            Path z = tmp.resolve("plain.zip");
            Files.write(z, plain);
            try (ZipFile zf = new ZipFile(z.toFile())) {
                assertNull(zf.getEntry("secrets.enc"), "no secrets unless asked");
                assertNotNull(zf.getEntry("chats/" + src.ctx().getBean(AgentHarness.class).sessions().list().get(0).chatId() + "/chat.json"));
                assertNull(zf.stream().filter(e -> e.getName().startsWith("files/")).findAny().orElse(null), "no files unless asked");
            }
            assertFalse(new String(plain, StandardCharsets.ISO_8859_1).contains("access-token-SECRET"));
        }
    }

    // ---- helpers

    /** The archive with one entry rewritten and the manifest checksum updated: a valid archive with changed content. */
    private static byte[] rewriteValid(Path zip, String entry, java.util.function.UnaryOperator<String> change) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (ZipFile in = new ZipFile(zip.toFile()); var z = new java.util.zip.ZipOutputStream(out)) {
            var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) RealHttpApp.JSON.readTree(in.getInputStream(in.getEntry("manifest.json")).readAllBytes());
            for (var e : java.util.Collections.list(in.entries())) {
                if (e.getName().equals("manifest.json")) continue;
                byte[] data = in.getInputStream(e).readAllBytes();
                if (e.getName().equals(entry)) {
                    String before = new String(data, StandardCharsets.UTF_8);
                    String after = change.apply(before);
                    assertNotEquals(before, after, "the rewrite changed nothing");
                    data = after.getBytes(StandardCharsets.UTF_8);
                    ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.get("sha256")).put(entry,
                            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data)));
                }
                z.putNextEntry(new java.util.zip.ZipEntry(e.getName()));
                z.write(data);
                z.closeEntry();
            }
            z.putNextEntry(new java.util.zip.ZipEntry("manifest.json"));
            z.write(RealHttpApp.JSON.writeValueAsBytes(manifest));
            z.closeEntry();
        }
        return out.toByteArray();
    }

    /** The archive with one entry rewritten and the old manifest kept: the checksum no longer matches. */
    private static byte[] rewriteEntry(Path zip, String entry, java.util.function.UnaryOperator<String> change) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (ZipFile in = new ZipFile(zip.toFile()); var z = new java.util.zip.ZipOutputStream(out)) {
            for (var e : java.util.Collections.list(in.entries())) {
                z.putNextEntry(new java.util.zip.ZipEntry(e.getName()));
                byte[] data = in.getInputStream(e).readAllBytes();
                if (e.getName().equals(entry)) data = change.apply(new String(data, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
                z.write(data);
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
