package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.web.RealHttpApp.Client;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** The OpenAPI description at {@code /api/openapi}: behind the gate like the rest of the API, and it lists the API. */
class OpenApiBootTest {

    @TempDir
    Path home;

    @Test
    void theDescriptionNeedsASignedInUserAndListsTheApi() throws Exception {
        try (ConfigurableApplicationContext c = RealHttpApp.start(home, "work")) {
            Client cl = new Client(c);
            assertEquals(401, cl.send("GET", "/api/openapi", null).statusCode());
            assertEquals(401, cl.send("GET", "/api/openapi.yaml", null).statusCode());
            assertEquals(404, cl.send("GET", "/v3/api-docs", null).statusCode(), "not on springdoc's open default path");

            assertEquals(200, cl.login("admin", "admin"));
            HttpResponse<String> r = cl.send("GET", "/api/openapi", null);
            assertEquals(200, r.statusCode(), r.body());
            JsonNode doc = RealHttpApp.JSON.readTree(r.body());
            assertTrue(doc.path("openapi").asText().startsWith("3."), doc.path("openapi").toString());
            JsonNode paths = doc.path("paths");
            assertTrue(paths.has("/api/chat"), paths.toString());
            assertTrue(paths.has("/api/me"), paths.toString());
            assertTrue(paths.has("/api/admin/users"), paths.toString());
            assertFalse(paths.has("/api/openapi"), "the description does not describe itself");

            HttpResponse<String> yaml = cl.send("GET", "/api/openapi.yaml", null);
            assertEquals(200, yaml.statusCode());
            assertTrue(yaml.body().startsWith("openapi:"), yaml.body());
        }
    }
}
