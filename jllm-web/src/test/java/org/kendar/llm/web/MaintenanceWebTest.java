package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.web.RealHttpApp.Client;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/** E1: the maintenance mode over real HTTP: 503 for users, admins served, not ready, public message, survives a restart. */
class MaintenanceWebTest {

    @TempDir
    Path home;

    private static JsonNode json(HttpResponse<String> r) throws Exception {
        return RealHttpApp.JSON.readTree(r.body());
    }

    private static void awaitMode(Client admin, String mode) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < end) {
            if (mode.equals(json(admin.send("GET", "/api/admin/maintenance", null)).path("mode").asText())) return;
            Thread.sleep(100);
        }
        fail("maintenance never became " + mode);
    }

    private static int status(Client c, String path) throws Exception {
        return c.send("GET", path, null).statusCode();
    }

    /** Readiness is cached for a few seconds: wait for it to follow. */
    private static void awaitReady(Client c, int expected) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < end) {
            if (status(c, "/api/health/ready") == expected) return;
            Thread.sleep(500);
        }
        assertEquals(expected, status(c, "/api/health/ready"));
    }

    @Test
    void maintenanceRefusesUsersServesAdminsAndSurvivesARestart() throws Exception {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w1", "--jllm.maintenance.drain-seconds=2")) {
            UserRepository users = c.getBean(UserRepository.class);
            users.create("bob", "Bob", roleOtherThanAdmin(c), PasswordHasher.hash("bob-password-1"), null);
            Client admin = new Client(c);
            Client bob = new Client(c);
            assertEquals(200, admin.login("admin", "admin"));
            assertEquals(200, bob.login("bob", "bob-password-1"));
            assertEquals(200, status(bob, "/api/chat"));
            assertEquals(200, status(admin, "/api/health/ready"));

            HttpResponse<String> on = admin.send("PUT", "/api/admin/maintenance", "{\"mode\":\"on\",\"message\":\"back at noon\"}");
            assertEquals(202, on.statusCode(), on.body());
            awaitMode(admin, "ON");

            HttpResponse<String> refused = bob.send("GET", "/api/chat", null);
            assertEquals(503, refused.statusCode());
            assertEquals("maintenance", json(refused).path("error").asText());
            assertTrue(refused.headers().firstValue("Retry-After").isPresent(), "Retry-After");
            assertEquals(503, bob.send("POST", "/api/chat", "{}").statusCode(), "writes are refused too");
            assertEquals(200, status(admin, "/api/chat"), "administrators stay served");
            assertEquals(200, status(admin, "/api/admin/maintenance"));
            JsonNode pub = json(new Client(c).send("GET", "/api/maintenance", null));
            assertEquals("ON", pub.path("mode").asText());
            assertEquals("back at noon", pub.path("message").asText(), "the public message");
            assertEquals(200, status(new Client(c), "/api/health/live"), "alive, but...");
            awaitReady(new Client(c), 503);
            assertTrue(json(admin.send("GET", "/api/admin/health", null)).toString().contains("maintenance"));
        }

        // a restart: it comes back in maintenance (the flag is in the store), over the same database
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w2")) {
            Client admin = new Client(c);
            assertEquals(200, admin.login("admin", "admin"));
            assertEquals("ON", json(admin.send("GET", "/api/maintenance", null)).path("mode").asText(), "it did not leave by itself");
            Client bob = new Client(c);
            bob.login("bob", "bob-password-1");
            assertEquals(503, bob.send("GET", "/api/chat", null).statusCode());
            assertEquals(200, admin.send("PUT", "/api/admin/maintenance", "{\"mode\":\"off\"}").statusCode());
            assertEquals("OFF", json(admin.send("GET", "/api/maintenance", null)).path("mode").asText());
            assertEquals(200, status(bob, "/api/chat"));
            awaitReady(new Client(c), 200);
            assertEquals(400, admin.send("PUT", "/api/admin/maintenance", "{\"mode\":\"sideways\"}").statusCode());
        }
    }

    @Test
    void anonymousAndNonAdminCannotUseTheBackupApi() throws Exception {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w3")) {
            UserRepository users = c.getBean(UserRepository.class);
            users.create("bob", "Bob", roleOtherThanAdmin(c), PasswordHasher.hash("bob-password-1"), null);
            Client anon = new Client(c);
            Client bob = new Client(c);
            assertEquals(200, bob.login("bob", "bob-password-1"));
            for (String path : new String[]{"/api/admin/backups", "/api/admin/maintenance"}) {
                assertEquals(401, anon.send("GET", path, null).statusCode(), path);
                assertEquals(403, bob.send("GET", path, null).statusCode(), path);
            }
            assertEquals(403, bob.send("POST", "/api/admin/backup", "{}").statusCode());
            assertEquals(403, bob.send("POST", "/api/admin/restore", "{}").statusCode());
            assertEquals(403, bob.send("PUT", "/api/admin/maintenance", "{\"mode\":\"on\"}").statusCode());
            HttpRequest req = HttpRequest.newBuilder(URI.create(anon.base + "/api/admin/restore/validate")).POST(HttpRequest.BodyPublishers.ofString("x")).build();
            assertEquals(401, anon.http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(200, status(anon, "/api/maintenance"), "only the state is public");
        }
    }

    private static String roleOtherThanAdmin(ConfigurableApplicationContext c) {
        return c.getBean(org.kendar.llm.web.commons.users.Permissions.class).roles().stream()
                .map(r -> r.name()).filter(n -> !n.equals("admin")).findFirst().orElseThrow();
    }
}
