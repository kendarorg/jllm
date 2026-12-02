package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.RoleSandbox;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.me.MeApi;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.web.WebauthFixture.json;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Allowed scopes per role and the user's picker, the warning and migration of a scope change, and the tarball download
 * (admin-granted permission; a user gets only their own archive).
 */
class SandboxScopeWebTest {

    @TempDir
    Path dir;

    private static Map<String, Object> sandbox(Object... kv) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("kind", "docker-open");
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private void devRole(WebauthFixture f, Cookie admin, Map<String, Object> sb) throws Exception {
        f.send(admin, "POST", "/api/admin/roles", Map.of("name", "dev", "tools", List.of("grep"), "sandbox", sb))
                .andExpect(status().isCreated());
    }

    @Test
    void roleScopesAreValidatedOneIsAutomaticSeveralLetTheUserPick() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        for (Map<String, Object> bad : List.of(sandbox("scopes", List.of("cloud")), sandbox("scopes", "chat"),
                sandbox("scopes", List.of("chat", "user"), "scope", "cloud"), sandbox("downloadBackups", "yes"))) {
            f.send(admin, "POST", "/api/admin/roles", Map.of("name", "bad", "tools", List.of("grep"), "sandbox", bad))
                    .andExpect(status().isBadRequest());
        }
        devRole(f, admin, sandbox("scopes", List.of("chat", "user"), "scope", "chat", "downloadBackups", true));
        RoleSandbox s = f.permissions.role("dev").orElseThrow().sandbox();
        assertEquals(List.of("chat", "user"), s.scopes());
        assertTrue(s.userChooses() && s.downloadBackups());

        // one allowed scope is used as is, with no choice
        f.send(admin, "PUT", "/api/admin/roles/dev", Map.of("tools", List.of("grep"), "sandbox",
                sandbox("scopes", List.of("user")))).andExpect(status().isOk());
        s = f.permissions.role("dev").orElseThrow().sandbox();
        assertEquals("user", s.scope());
        assertFalse(s.userChooses());
        assertEquals(List.of("user"), s.allowedScopes());
        assertFalse(s.downloadBackups(), "the permission is off unless the admin sets it");
    }

    @Test
    void thePickerChangesTheScopeOnlyAmongTheAllowedAndAfterTheWarning() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        devRole(f, admin, sandbox("scopes", List.of("chat", "user"), "scope", "chat"));
        f.users.setRole("rita", "dev");
        String chat = f.harness.sessions().create("t", "rita").chatId();
        Cookie rita = f.signIn("rita");

        JsonNode me = json(f.get(rita, "/api/me/sandbox").andExpect(status().isOk()));
        assertTrue(me.path("canChoose").asBoolean());
        assertEquals("chat", me.path("scope").asText());
        assertEquals(2, me.path("scopes").size());

        f.send(rita, "PUT", "/api/me/sandbox", Map.of("scope", "cloud")).andExpect(status().isBadRequest());
        // the warning: nothing changes without the confirmation
        f.send(rita, "PUT", "/api/me/sandbox", Map.of("scope", "user")).andExpect(status().isConflict());
        assertEquals("chat", f.permissions.sandboxOf(f.users, "rita").scope());
        assertTrue(f.sandbox.migrations.isEmpty());

        JsonNode done = json(f.send(rita, "PUT", "/api/me/sandbox", Map.of("scope", "user", "confirmMigration", true))
                .andExpect(status().isOk()));
        assertEquals("user", done.path("scope").asText());
        assertEquals(List.of("rita:chat->user:[" + chat + "]"), f.sandbox.migrations);
        assertEquals(1, done.path("migration").path("rita").path("migrated").size());
        assertEquals("user", f.permissions.sandboxOf(f.users, "rita").scope());

        // the same pick again moves nothing
        f.send(rita, "PUT", "/api/me/sandbox", Map.of("scope", "user")).andExpect(status().isOk());
        assertEquals(1, f.sandbox.migrations.size());

        // a role with one scope or no container has nothing to pick
        f.send(admin, "PUT", "/api/admin/roles/dev", Map.of("tools", List.of("grep"), "sandbox",
                sandbox("scopes", List.of("chat"), "confirmMigration", true))).andExpect(status().isOk());
        f.send(rita, "PUT", "/api/me/sandbox", Map.of("scope", "user")).andExpect(status().isConflict());
        assertEquals("chat", json(f.get(rita, "/api/me/sandbox")).path("scope").asText(), "the pick no longer applies");
        f.send(f.signIn("gus"), "PUT", "/api/me/sandbox", Map.of("scope", "chat")).andExpect(status().isConflict());
    }

    @Test
    void anAdminScopeChangeNeedsConfirmationThenMovesTheWorkspacesOfTheUsersItChanges() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        devRole(f, admin, sandbox("scope", "chat"));
        f.users.setRole("rita", "dev");
        f.users.setRole("gus", "dev");
        f.harness.sessions().create("t", "rita");
        String gusChat = f.harness.sessions().create("t", "gus").chatId();

        Map<String, Object> toUser = Map.of("tools", List.of("grep"), "sandbox", sandbox("scope", "user"));
        JsonNode warn = json(f.send(admin, "PUT", "/api/admin/roles/dev", toUser).andExpect(status().isConflict()));
        assertTrue(warn.path("error").asText().contains("drops the containers of 2 user(s)")
                && warn.path("error").asText().contains("only their workspace"), warn.toString());
        assertEquals("chat", f.permissions.role("dev").orElseThrow().sandbox().scope(), "a refused save changes nothing");
        assertTrue(f.sandbox.migrations.isEmpty());

        // a failed move is reported, the role is saved
        f.sandbox.result = u -> u.equals("gus")
                ? new org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Migration(List.of(), List.of("chat/x: storage down"), List.of())
                : new org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Migration(List.of("chat/y"), List.of(), List.of("user/rita"));
        JsonNode ok = json(f.send(admin, "PUT", "/api/admin/roles/dev", Map.of("tools", List.of("grep"),
                "sandbox", sandbox("scope", "user", "confirmMigration", true))).andExpect(status().isOk()));
        assertEquals("user", f.permissions.role("dev").orElseThrow().sandbox().scope());
        assertEquals(2, f.sandbox.migrations.size());
        assertTrue(f.sandbox.migrations.contains("gus:chat->user:[" + gusChat + "]"));
        assertEquals("storage down", ok.path("migration").path("gus").path("failed").get(0).asText().replace("chat/x: ", ""));
        assertEquals("user/rita", ok.path("migration").path("rita").path("overQuota").get(0).asText());

        // editing something else does not move anything
        f.send(admin, "PUT", "/api/admin/roles/dev", Map.of("tools", List.of("grep", "read_file"), "sandbox", sandbox("scope", "user")))
                .andExpect(status().isOk());
        assertEquals(2, f.sandbox.migrations.size());
        // the single-setting route is guarded the same way
        f.send(admin, "PUT", "/api/admin/roles/dev/settings/sandbox", sandbox("scope", "chat")).andExpect(status().isConflict());
        f.send(admin, "PUT", "/api/admin/roles/dev/settings/sandbox", sandbox("scope", "chat", "confirmMigration", true))
                .andExpect(status().isOk());
        assertEquals(4, f.sandbox.migrations.size());
    }

    private MeApi meApi(WebauthFixture f) {
        return new MeApi(f.users, f.permissions, f.skills, f.sessions, f.throttle, f.harness,
                new org.kendar.llm.web.commons.admin.ToolCatalogView(f.harness), f.sandbox);
    }

    private static byte[] bytes(org.kendar.llm.web.commons.ByteStream s) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        s.writer().writeTo(out);
        return out.toByteArray();
    }

    @Test
    void theTarballDownloadNeedsTheAdminGrantAndServesOnlyTheCallersOwnArchive() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        devRole(f, admin, sandbox("scope", "chat", "downloadBackups", true));
        f.send(admin, "POST", "/api/admin/roles", Map.of("name", "plain", "tools", List.of("grep"), "sandbox", sandbox("scope", "chat")))
                .andExpect(status().isCreated());
        f.users.setRole("rita", "dev");
        f.users.setRole("gus", "dev");
        f.users.create("pam", "Pam", "plain", null, null);
        String ritaChat = f.harness.sessions().create("t", "rita").chatId();
        String gusChat = f.harness.sessions().create("t", "gus").chatId();
        String pamChat = f.harness.sessions().create("t", "pam").chatId();
        f.sandbox.userOf.put(ritaChat, "rita");
        f.sandbox.userOf.put(gusChat, "gus");
        f.sandbox.userOf.put(pamChat, "pam");
        f.sandbox.archives.put("chat/" + ritaChat, "rita-zip".getBytes());
        f.sandbox.archiveUser.put("chat/" + ritaChat, "rita");
        f.sandbox.archives.put("chat/" + gusChat, "gus-zip".getBytes());
        f.sandbox.archiveUser.put("chat/" + gusChat, "gus");
        f.sandbox.archives.put("chat/" + pamChat, "pam-zip".getBytes());
        f.sandbox.archiveUser.put("chat/" + pamChat, "pam");
        MeApi me = meApi(f);
        var rita = f.users.find("rita").orElseThrow();
        var pam = f.users.find("pam").orElseThrow();

        var own = me.downloadBackup(ritaChat, rita);
        assertEquals("application/zip", own.contentType());
        assertEquals(8L, own.length());
        assertEquals("rita-zip", new String(bytes(own)));

        // another user's archive: refused as if the chat did not exist, and the owner's archive is not leaked
        assertEquals(404, assertThrows(ApiException.class, () -> me.downloadBackup(gusChat, rita)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> me.downloadBackup("no-such-chat", rita)).status());
        // an admin gets no one else's either
        assertEquals(404, assertThrows(ApiException.class, () -> me.downloadBackup(ritaChat, f.users.find("admin").orElseThrow())).status());
        // the permission is the role's, granted by an admin
        assertEquals(403, assertThrows(ApiException.class, () -> me.downloadBackup(pamChat, pam)).status());
        // a stored archive that is not the caller's (a wrong owner mapping) is refused too
        f.sandbox.archiveUser.put("chat/" + ritaChat, "gus");
        assertEquals(404, assertThrows(ApiException.class, () -> me.downloadBackup(ritaChat, rita)).status());
        f.sandbox.archiveUser.put("chat/" + ritaChat, "rita");

        // the user scope archive holds the user's chats: owner key is the user's
        f.sandbox.scope = "user";
        f.sandbox.archives.put("user/rita", "all-rita".getBytes());
        f.sandbox.archiveUser.put("user/rita", "rita");
        assertEquals("all-rita", new String(bytes(me.downloadBackup(ritaChat, rita))));
        assertEquals(404, assertThrows(ApiException.class, () -> me.downloadBackup(gusChat, rita)).status());

        // back up now, then it is there
        f.sandbox.archives.remove("user/rita");
        var made = me.backupNow(Map.of("chat", ritaChat), rita);
        assertTrue(made.get("message").toString().contains("user/rita"));
        assertEquals(5L, made.get("size"));
        assertEquals(403, assertThrows(ApiException.class, () -> me.backupNow(Map.of("chat", pamChat), pam)).status());
    }
}
