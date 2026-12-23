package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.audit.AuditPlugin;
import org.kendar.llm.audit.FileAuditStore;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.web.RealHttpApp.Client;
import org.kendar.llm.web.sql.SqlAuditStore;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** The audit store chosen by {@code jllm.audit.store}, fed by the plugin and read through {@code /api/admin/audit}. */
class AuditBootTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path home;

    /** Signs in (one wrong attempt first), creates a role, and waits until the writer has stored it all. */
    private static Client activity(ConfigurableApplicationContext c) throws Exception {
        Client cl = new Client(c);
        assertEquals(401, cl.login("admin", "not-the-password"));
        assertEquals(200, cl.login("admin", "admin"));
        assertEquals(201, cl.send("POST", "/api/admin/roles", "{\"name\":\"docs\",\"tools\":[]}").statusCode());
        assertTrue(c.getBean(AuditPlugin.class).flush(Duration.ofSeconds(10)));
        return cl;
    }

    private static JsonNode page(Client cl, String query) throws Exception {
        HttpResponse<String> r = cl.send("GET", "/api/admin/audit" + query, null);
        assertEquals(200, r.statusCode(), r.body());
        return JSON.readTree(r.body());
    }

    private static void readsAndVerifies(Client cl) throws Exception {
        JsonNode signins = page(cl, "?action=auth.signin&limit=10").path("records");
        assertTrue(signins.size() >= 2, signins.toString());
        assertEquals("auth.signin", signins.get(0).path("action").asText(), "newest first");
        assertEquals("admin", signins.get(0).path("actor").asText());
        assertEquals("auth.signin.failed", signins.get(1).path("action").asText());
        assertFalse(signins.toString().contains("not-the-password"));

        JsonNode byAdmin = page(cl, "?actor=admin&target=docs").path("records");
        assertTrue(byAdmin.size() >= 1, "the role change is recorded: " + byAdmin);

        JsonNode first = page(cl, "?limit=1");
        assertEquals(1, first.path("records").size());
        assertTrue(first.path("more").asBoolean());
        assertEquals(400, cl.send("GET", "/api/admin/audit?limit=0", null).statusCode());
        assertEquals(400, cl.send("GET", "/api/admin/audit?from=yesterday", null).statusCode());

        HttpResponse<String> csv = cl.send("GET", "/api/admin/audit/export?format=csv", null);
        assertEquals(200, csv.statusCode());
        assertTrue(csv.body().startsWith("id,at,actor,action,target,detail,node,chatId\n"), csv.body());
        assertTrue(csv.body().contains(",auth.signin,"));
        HttpResponse<String> jsonl = cl.send("GET", "/api/admin/audit/export", null);
        assertEquals(200, jsonl.statusCode());
        for (String line : jsonl.body().split("\n")) assertTrue(JSON.readTree(line).has("action"), line);

        JsonNode v = JSON.readTree(cl.send("GET", "/api/admin/audit/verify", null).body());
        assertTrue(v.path("ok").asBoolean(), v.toString());
        assertTrue(v.path("checked").asLong() >= 3, v.toString());
    }

    @Test
    void sqlStoreByDefaultWithTheSqlStore() throws Exception {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w1")) {
            assertInstanceOf(SqlAuditStore.class, c.getBean(AuditStore.class));
            readsAndVerifies(activity(c));
        }
    }

    @Test
    void fileStoreNextToTheSqlStore() throws Exception {
        Path dir = home.resolve("audit-files");
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w2", "--jllm.audit.store=file",
                "--jllm.audit.dir=" + RealHttpApp.slashes(dir))) {
            assertInstanceOf(FileAuditStore.class, c.getBean(AuditStore.class));
            assertEquals(1, c.getBeansOfType(AuditStore.class).size());
            readsAndVerifies(activity(c));
        }
        try (Stream<Path> files = Files.list(dir)) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString().matches("audit-\\d{4}-\\d{2}-\\d{2}\\.jsonl")));
        }
    }

    @Test
    void noneMeansNoStoreAndNoPlugin() throws Exception {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w3", "--jllm.audit.store=none")) {
            assertTrue(c.getBeansOfType(AuditStore.class).isEmpty());
            assertTrue(c.getBeansOfType(AuditPlugin.class).isEmpty());
            Client cl = new Client(c);
            assertEquals(200, cl.login("admin", "admin"));
            assertEquals(404, cl.send("GET", "/api/admin/audit", null).statusCode());
        }
    }

    @Test
    void onlyAdministratorsReadTheTrail() throws Exception {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w4")) {
            Client cl = new Client(c);
            assertEquals(401, cl.send("GET", "/api/admin/audit", null).statusCode());
            assertEquals(200, cl.login("guest", "guest"));
            assertEquals(403, cl.send("GET", "/api/admin/audit", null).statusCode());
        }
    }

    @Test
    void siemForwardingNeedsTheSqlStoreAndReportsItsLag() throws Exception {
        String[] siem = {"--jllm.audit.siem.type=http", "--jllm.audit.siem.url=http://127.0.0.1:9/audit"};
        assertThrows(Exception.class, () -> RealHttpApp.start(home, "w8", "--jllm.audit.store=file",
                "--jllm.audit.dir=" + RealHttpApp.slashes(home.resolve("audit-siem")), siem[0], siem[1]).close());
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "w9", siem[0], siem[1])) {
            Client cl = new Client(c);
            assertEquals(200, cl.login("admin", "admin"));
            HttpResponse<String> r = cl.send("GET", "/api/admin/audit/forwarding", null);
            assertEquals(200, r.statusCode(), r.body());
            JsonNode sinks = JSON.readTree(r.body()).path("sinks");
            assertEquals(1, sinks.size(), r.body());
            assertEquals("http", sinks.get(0).path("sink").asText());
            assertTrue(sinks.get(0).path("pending").asLong() >= 0);
        }
    }

    @Test
    void invalidSettingsStopTheStart() {
        assertThrows(Exception.class, () -> RealHttpApp.start(home, "w5", "--jllm.audit.store=elastic").close());
        assertThrows(Exception.class, () -> RealHttpApp.start(home, "w6", "--jllm.store=file",
                "--jllm.audit.store=sql").close());
        assertThrows(Exception.class, () -> RealHttpApp.start(home, "w7", "--jllm.audit.onFull=maybe").close());
    }
}
