package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.web.commons.admin.DockerHostSettings;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.web.WebauthFixture.json;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Admin API of the role sandbox limits and clean-up, and of the docker host allowlist with the per-user override. */
class SandboxAdminTest {

    @TempDir
    Path dir;

    @Test
    void roleLimitsAndCleanupAreValidatedOnSaveAndShownBack() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        Map<String, Object> ok = Map.of("kind", "docker-isolated", "scope", "chat",
                "limits", Map.of("memory", "256m", "cpus", "0.5", "pidsLimit", 64),
                "cleanup", Map.of("idleMinutes", 20, "action", "backup-remove", "retentionDays", 3,
                        "maxWorkspaceBytes", 1000000, "maxImageBytes", 2000000));
        JsonNode saved = json(f.send(admin, "POST", "/api/admin/roles", Map.of("name", "temp", "tools", List.of("grep"),
                "sandbox", ok)).andExpect(status().isCreated()));
        assertEquals("256m", saved.path("sandbox").path("limits").path("memory").asText());
        assertEquals(2000000, saved.path("sandbox").path("cleanup").path("maxImageBytes").asLong());
        var stored = f.permissions.role("temp").orElseThrow().sandbox();
        assertEquals(64, stored.limits().pidsLimit());
        assertEquals("backup-remove", stored.cleanup().action());
        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("kind", "docker-open", "limits", Map.of("memory", "lots")),
                Map.of("kind", "docker-open", "limits", Map.of("pidsLimit", 1)),
                Map.of("kind", "docker-open", "cleanup", Map.of("action", "explode")),
                Map.of("kind", "docker-open", "cleanup", Map.of("maxImageBytes", -1)),
                Map.of("kind", "docker-open", "cleanup", Map.of("idleMinutes", -1)))) {
            f.send(admin, "PUT", "/api/admin/roles/temp", Map.of("tools", List.of("grep"), "sandbox", bad))
                    .andExpect(status().isBadRequest());
            f.send(admin, "PUT", "/api/admin/roles/temp/settings/sandbox", bad).andExpect(status().isBadRequest());
        }
        assertEquals("256m", f.permissions.role("temp").orElseThrow().sandbox().limits().memory(), "a refused save changes nothing");
    }

    @Test
    void dockerHostAllowlistIsAdminOnlyValidatedAndTheUserOverrideCanOnlyNameAnEntry() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        f.get(f.signIn("rita"), "/api/admin/sandbox/docker-hosts").andExpect(status().isForbidden());
        f.send(f.signIn("rita"), "PUT", "/api/admin/users/rita/docker-host", Map.of("dockerHost", "x")).andExpect(status().isForbidden());

        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("hosts", List.of(Map.of("name", "A B", "host", "tcp://h:2376"))),
                Map.of("hosts", List.of(Map.of("name", "a", "host", "http://h"))),
                Map.of("hosts", List.of(Map.of("name", "a", "host", "tcp://h:1"), Map.of("name", "a", "host", "tcp://h:2"))),
                Map.of("hosts", List.of(Map.of("name", "a", "host", "tcp://h:1", "trustStorePassword", "plain-secret"))),
                Map.of("main", "ghost", "hosts", List.of(Map.of("name", "a", "host", "tcp://h:1"))),
                Map.of("hosts", List.of(Map.of("name", "a", "host", "tcp://h:1", "extra", 1))))) {
            f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", bad).andExpect(status().isBadRequest());
        }

        JsonNode put = json(f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("main", "east", "hosts", List.of(
                Map.of("name", "east", "host", "tcp://east:2376", "trustStore", "/etc/east.p12", "trustStorePassword", "env:EAST_PW"),
                Map.of("name", "west", "host", "ssh://jllm@west"))))
                .andExpect(status().isOk()));
        assertEquals("east", put.path("main").asText());
        assertEquals(2, put.path("hosts").size());
        assertTrue(f.settingsSink.get(DockerHostSettings.SECTION).isPresent(), "stored as a host section");

        // an override names an entry, never a URL
        f.send(admin, "PUT", "/api/admin/users/rita/docker-host", Map.of("dockerHost", "tcp://evil:2375")).andExpect(status().isBadRequest());
        f.send(admin, "PUT", "/api/admin/users/nobody/docker-host", Map.of("dockerHost", "west")).andExpect(status().isNotFound());
        JsonNode row = json(f.send(admin, "PUT", "/api/admin/users/rita/docker-host", Map.of("dockerHost", "west")).andExpect(status().isOk()));
        assertEquals("west", row.path("dockerHost").asText());
        var resolve = new DockerHostSettings(f.settingsSink, n -> "pw-of-" + n).forUsers(f.users);
        assertEquals("tcp://east:2376", resolve.apply("gus").host(), "no override: the main host");
        assertEquals("ssh://jllm@west", resolve.apply("rita").host());
        assertEquals("pw-of-EAST_PW", resolve.apply("gus").trustStorePassword(), "the reference is resolved from the environment");

        // an entry a user points at cannot be dropped
        f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("main", "east", "hosts", List.of(
                Map.of("name", "east", "host", "tcp://east:2376")))).andExpect(status().isBadRequest());
        JsonNode shown = json(f.get(admin, "/api/admin/sandbox/docker-hosts"));
        assertEquals("west", shown.path("inUse").path(0).asText());
        f.send(admin, "PUT", "/api/admin/users/rita/docker-host", Map.of()).andExpect(status().isOk());
        f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("main", "east", "hosts", List.of(
                Map.of("name", "east", "host", "tcp://east:2376")))).andExpect(status().isOk());
        assertNull(DockerHostSettings.overrideOf(f.users.find("rita").orElseThrow()));

        // spreading the users without an override over every host (what the admin panel's select sends)
        f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("placement", "random", "hosts", List.of(
                Map.of("name", "east", "host", "tcp://east:2376")))).andExpect(status().isBadRequest());
        JsonNode spread = json(f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("placement", "least-loaded",
                "hosts", List.of(Map.of("name", "east", "host", "tcp://east:2376"),
                        Map.of("name", "west", "host", "ssh://jllm@west")))).andExpect(status().isOk()));
        assertEquals("least-loaded", spread.path("placement").asText());
        assertEquals("least-loaded", json(f.get(admin, "/api/admin/sandbox/docker-hosts")).path("placement").asText());
        assertEquals(2, new DockerHostSettings(f.settingsSink).pool().size());
        JsonNode back = json(f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("placement", "main",
                "hosts", List.of(Map.of("name", "east", "host", "tcp://east:2376")))).andExpect(status().isOk()));
        assertTrue(back.path("placement").isMissingNode(), "the default is not stored");
    }

    @Test
    void aLostDockerHostIsRecoveredOutOfThePoolIgnoredAsAnOverrideAndUsedAgainOnlyWhenEmpty() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("placement", "least-loaded", "hosts", List.of(
                Map.of("name", "east", "host", "tcp://east:2376"),
                Map.of("name", "west", "host", "ssh://jllm@west")))).andExpect(status().isOk());
        f.send(admin, "PUT", "/api/admin/users/rita/docker-host", Map.of("dockerHost", "west")).andExpect(status().isOk());
        f.send(f.signIn("rita"), "POST", "/api/admin/sandbox/docker-hosts/west/lost", null).andExpect(status().isForbidden());
        f.send(admin, "POST", "/api/admin/sandbox/docker-hosts/ghost/lost", null).andExpect(status().isBadRequest());

        JsonNode lost = json(f.send(admin, "POST", "/api/admin/sandbox/docker-hosts/west/lost", null).andExpect(status().isOk()));
        assertEquals(List.of("ssh://jllm@west"), f.sandbox.recovered, "its containers are forgotten and their rows released");
        assertEquals("user/u1", lost.path("recovered").get(0).path("owner").asText());
        assertEquals("s1", lost.path("recovered").get(0).path("snapshot").asText());
        assertTrue(lost.path("hosts").get(1).path("lost").asBoolean());
        DockerHostSettings hosts = new DockerHostSettings(f.settingsSink);
        assertEquals(List.of("tcp://east:2376"), hosts.pool().stream().map(h -> h.host()).toList());
        assertNull(hosts.forUsers(f.users).apply("rita"), "the override names a lost host: ignored, the pool decides");
        assertTrue(f.audit.stream().anyMatch(a -> a.startsWith("docker-host.lost admin west")), f.audit.toString());
        // the last host of the pool cannot be lost
        f.send(admin, "POST", "/api/admin/sandbox/docker-hosts/east/lost", null).andExpect(status().isBadRequest());

        // back in use only once it answers and is empty
        f.sandbox.empty = false;
        f.send(admin, "DELETE", "/api/admin/sandbox/docker-hosts/west/lost", null).andExpect(status().isConflict());
        f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("placement", "least-loaded", "hosts", List.of(
                Map.of("name", "east", "host", "tcp://east:2376"),
                Map.of("name", "west", "host", "ssh://jllm@west")))).andExpect(status().isConflict());
        assertTrue(hosts.lost("west"));
        f.sandbox.empty = true;
        JsonNode back = json(f.send(admin, "DELETE", "/api/admin/sandbox/docker-hosts/west/lost", null).andExpect(status().isOk()));
        assertFalse(back.path("hosts").get(1).has("lost"));
        assertEquals("ssh://jllm@west", hosts.forUsers(f.users).apply("rita").host());

        // marking it lost through the list recovers it as well
        f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("placement", "least-loaded", "hosts", List.of(
                Map.of("name", "east", "host", "tcp://east:2376"),
                Map.of("name", "west", "host", "ssh://jllm@west", "lost", true)))).andExpect(status().isOk());
        assertEquals(List.of("ssh://jllm@west", "ssh://jllm@west"), f.sandbox.recovered);
    }

    @Test
    void allowedImagesAreAdminOnlyValidatedAndRolesCanOnlyPickListedOnesOfTheirMode() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        f.get(f.signIn("rita"), "/api/admin/sandbox/images").andExpect(status().isForbidden());
        f.send(f.signIn("rita"), "PUT", "/api/admin/sandbox/images", Map.of("images", List.of())).andExpect(status().isForbidden());
        String digest = "sha256:" + "a".repeat(64);
        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("images", List.of(Map.of("name", "A B", "image", "py:3", "mode", "isolated"))),
                Map.of("images", List.of(Map.of("name", "a", "image", "py:3", "mode", "open"))),
                Map.of("images", List.of(Map.of("name", "a", "image", "py:3", "digest", "sha256:short", "mode", "isolated"))),
                Map.of("images", List.of(Map.of("name", "a", "image", "py:3", "mode", "isolated"), Map.of("name", "a", "image", "py:4", "mode", "isolated"))),
                Map.of("images", List.of(Map.of("name", "a", "image", "py 3", "mode", "isolated"))),
                Map.of("images", List.of(Map.of("name", "a", "image", "py:3", "mode", "isolated", "x", 1))))) {
            f.send(admin, "PUT", "/api/admin/sandbox/images", bad).andExpect(status().isBadRequest());
        }
        JsonNode put = json(f.send(admin, "PUT", "/api/admin/sandbox/images", Map.of("images", List.of(
                Map.of("name", "safe", "image", "python:3.12-slim", "digest", digest, "mode", "isolated"),
                Map.of("name", "tools", "image", "maven:3", "mode", "exposed")))).andExpect(status().isOk()));
        assertTrue(put.path("images").get(0).path("pinned").asBoolean());
        assertEquals("python:3.12-slim@" + digest, put.path("images").get(0).path("reference").asText());
        assertFalse(put.path("images").get(1).path("pinned").asBoolean(), "a bare tag is flagged for the UI warning");

        // a role names listed images only, of the mode of its kind, with a default when it has several
        Map<String, Object> isolated = Map.of("kind", "docker-isolated", "images", List.of("safe"));
        json(f.send(admin, "POST", "/api/admin/roles", Map.of("name", "temp", "tools", List.of("grep"), "sandbox", isolated))
                .andExpect(status().isCreated()));
        assertEquals("safe", f.permissions.role("temp").orElseThrow().sandbox().chosenImage());
        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("kind", "docker-isolated", "images", List.of("ghost")),
                Map.of("kind", "docker-isolated", "images", List.of("tools")),
                Map.of("kind", "docker-open", "images", List.of("safe")),
                Map.of("kind", "docker-open", "images", List.of("tools", "tools2"), "defaultImage", "tools"),
                Map.of("kind", "docker-isolated", "images", List.of("safe"), "defaultImage", "tools"))) {
            f.send(admin, "PUT", "/api/admin/roles/temp", Map.of("tools", List.of("grep"), "sandbox", bad))
                    .andExpect(status().isBadRequest());
        }
        assertEquals("safe", f.permissions.role("temp").orElseThrow().sandbox().chosenImage(), "a refused save changes nothing");
        // the list cannot drop or re-mode an image a role uses
        f.send(admin, "PUT", "/api/admin/sandbox/images", Map.of("images", List.of(
                Map.of("name", "tools", "image", "maven:3", "mode", "exposed")))).andExpect(status().isBadRequest());
        f.send(admin, "PUT", "/api/admin/sandbox/images", Map.of("images", List.of(
                Map.of("name", "safe", "image", "python:3.12-slim", "mode", "exposed")))).andExpect(status().isBadRequest());
        JsonNode shown = json(f.get(admin, "/api/admin/sandbox/images"));
        assertEquals("temp", shown.path("images").get(0).path("roles").get(0).asText());
    }

    @Test
    void deletingAUserRunsTheLifecycleStepsAndAFailureKeepsTheUser() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        List<String> dropped = new java.util.ArrayList<>();
        f.lifecycle.register("sandbox", dropped::add);
        f.send(admin, "DELETE", "/api/admin/users/rita", null).andExpect(status().isNoContent());
        assertEquals(List.of("rita"), dropped);
        assertTrue(f.users.find("rita").isEmpty());
        f.lifecycle.register("litellm-key", u -> { throw new IllegalStateException("proxy down"); });
        f.send(admin, "DELETE", "/api/admin/users/gus", null).andExpect(status().isInternalServerError());
        assertTrue(f.users.find("gus").isPresent(), "kept so the delete can be retried");
        f.lifecycle.register("litellm-key", u -> { });
        f.send(admin, "DELETE", "/api/admin/users/gus", null).andExpect(status().isNoContent());
    }

    @Test
    void userExpiryIsSetClearedAndSweptThroughTheDeletePath() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        assertTrue(json(f.get(admin, "/api/admin/users")).get(0).path("expiresAt").isNull(), "empty by default");
        f.send(admin, "PUT", "/api/admin/users/rita", Map.of("expiresAt", "tomorrow-ish")).andExpect(status().isBadRequest());
        var past = java.time.Instant.parse("2020-01-01T00:00:00Z");
        JsonNode set = json(f.send(admin, "PUT", "/api/admin/users/rita", Map.of("expiresAt", past.toString()))
                .andExpect(status().isOk()));
        assertEquals(past.toString(), set.path("expiresAt").asText());
        assertEquals(past, f.users.find("rita").orElseThrow().expiresAt());
        f.send(admin, "PUT", "/api/admin/users/rita", java.util.Collections.singletonMap("expiresAt", null))
                .andExpect(status().isOk());
        assertNull(f.users.find("rita").orElseThrow().expiresAt(), "cleared");

        var api = new org.kendar.llm.web.commons.admin.AdminApi(f.users, f.permissions, f.skills, f.sessions, f.harness,
                f.catalog, f.roleMapping, f.throttle, new DockerHostSettings(f.settingsSink),
                new org.kendar.llm.web.commons.admin.ImageSettings(f.settingsSink),
                new org.kendar.llm.web.commons.admin.InstallationSettings(f.settingsSink),
                f.lifecycle, f.sandbox, org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled());
        List<String> dropped = new java.util.ArrayList<>();
        f.lifecycle.register("sandbox", dropped::add);
        var now = java.time.Instant.parse("2026-12-01T00:00:00Z");
        f.users.setExpiry("rita", past);
        f.users.setExpiry("admin", now.plusSeconds(3600)); // in the future
        assertEquals(List.of("rita"), api.expireUsers(now), "only the expired one; gus has no expiry");
        assertEquals(List.of("rita"), dropped, "same path as the admin delete: the lifecycle steps run");
        assertTrue(f.users.find("rita").isEmpty());
        assertTrue(f.users.find("gus").isPresent());
        assertTrue(f.users.find("admin").isPresent());
        // a failing step keeps the user, the next sweep retries
        f.users.setExpiry("gus", past);
        f.lifecycle.register("litellm-key", u -> { throw new IllegalStateException("proxy down"); });
        assertEquals(List.of(), api.expireUsers(now));
        assertTrue(f.users.find("gus").isPresent());
        f.lifecycle.register("litellm-key", u -> { });
        assertEquals(List.of("gus"), api.expireUsers(now));
        // the last admin is never swept
        f.users.setExpiry("admin", past);
        assertEquals(List.of(), api.expireUsers(now));
        assertTrue(f.users.find("admin").isPresent());
    }

    @Test
    void adminChangesAreAuditedWithTheirActor() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        f.send(admin, "POST", "/api/admin/roles", Map.of("name", "temp", "tools", List.of("grep"),
                "sandbox", Map.of("kind", "docker-isolated", "scope", "chat"))).andExpect(status().isCreated());
        f.send(admin, "PUT", "/api/admin/sandbox/docker-hosts", Map.of("hosts", List.of(
                Map.of("name", "main2", "host", "tcp://10.0.0.5:2376")))).andExpect(status().isOk());
        f.send(admin, "PUT", "/api/admin/users/rita/docker-host", Map.of("dockerHost", "main2")).andExpect(status().isOk());
        f.send(admin, "PUT", "/api/admin/users/rita", Map.of("role", "temp")).andExpect(status().isOk());
        f.send(admin, "PUT", "/api/admin/sandbox/images", Map.of("images", List.of(
                Map.of("name", "safe", "image", "python:3.12-slim", "mode", "isolated")))).andExpect(status().isOk());
        f.send(admin, "PUT", "/api/admin/roles/temp", Map.of("tools", List.of("grep", "read_file"),
                "sandbox", Map.of("kind", "docker-isolated", "scope", "chat", "limits", Map.of("memory", "128m"))))
                .andExpect(status().isOk());
        f.send(admin, "DELETE", "/api/admin/users/gus", null).andExpect(status().isNoContent());
        for (String expected : List.of("role.save admin temp", "docker-hosts.update admin docker-hosts",
                "user.docker-host admin rita", "user.role admin rita", "images.update admin sandbox-images",
                "user.delete admin gus")) {
            assertTrue(f.audit.contains(expected), expected + " in " + f.audit);
        }
        // a refused change is not audited
        int before = f.audit.size();
        f.send(admin, "PUT", "/api/admin/roles/temp", Map.of("tools", List.of("grep"),
                "sandbox", Map.of("kind", "docker-open", "limits", Map.of("memory", "lots")))).andExpect(status().isBadRequest());
        assertEquals(before, f.audit.size());
    }
}
