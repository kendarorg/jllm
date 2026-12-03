package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.RunLimits;
import org.kendar.llm.harness.auth.UserLimits;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.web.WebauthFixture.json;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The per-user override of the run limits: admin-only write, validation, file store, resolution through the policy. */
class UserLimitsApiTest {

    @TempDir
    Path dir;

    private static final String PATH = "/api/admin/users/rita/limits";

    @Test
    void anAdminSetsMergesAndClearsTheOverride() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");

        JsonNode r = json(f.send(admin, "PUT", PATH, Map.of("subAgentTimeoutSeconds", 120, "turnExtensionEnabled", true))
                .andExpect(status().isOk()));
        assertEquals(120, r.path("limits").path("subAgentTimeoutSeconds").asInt());
        assertTrue(r.path("limits").path("turnExtensionEnabled").asBoolean());
        assertEquals(new UserLimits(120, null, true, null, null, null), f.users.find("rita").orElseThrow().limits());

        // an absent key is kept, null removes
        Map<String, Object> change = new java.util.HashMap<>();
        change.put("maxExtensions", 9);
        change.put("subAgentTimeoutSeconds", null);
        f.send(admin, "PUT", PATH, change).andExpect(status().isOk());
        assertEquals(new UserLimits(null, null, true, 9, null, null), f.users.find("rita").orElseThrow().limits());

        // the list shows it, only for the user it is set on
        JsonNode list = json(f.get(admin, "/api/admin/users").andExpect(status().isOk()));
        for (JsonNode u : list) {
            assertEquals("rita".equals(u.path("id").asText()) ? 2 : 0, u.path("limits").size(), u.toString());
        }

        Map<String, Object> clear = new java.util.HashMap<>();
        clear.put("turnExtensionEnabled", null);
        clear.put("maxExtensions", null);
        f.send(admin, "PUT", PATH, clear).andExpect(status().isOk());
        assertTrue(f.users.find("rita").orElseThrow().limits().isEmpty());
        assertFalse(Files.readString(dir.resolve("users/rita.json")).contains("limits"), "nothing is stored when empty");
    }

    @Test
    void onlyAnAdminWritesAndTheUsersOwnEndpointsCannot() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie rita = f.signIn("rita");
        Cookie gus = f.signIn("gus");

        f.send(rita, "PUT", PATH, Map.of("subAgentTimeoutSeconds", 86_400)).andExpect(status().isForbidden());
        f.send(gus, "PUT", PATH, Map.of("subAgentTimeoutSeconds", 86_400)).andExpect(status().isForbidden());
        f.mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(PATH)
                .contentType("application/json").content("{\"maxExtensions\":100}")).andExpect(status().isUnauthorized());
        // nor through the admin user update or the user's own endpoints, whatever the body says
        f.send(rita, "PUT", "/api/admin/users/rita", Map.of("limits", Map.of("maxExtensions", 100)))
                .andExpect(status().isForbidden());
        Map<String, Object> sneaky = Map.of("disabled", List.of(), "limits", Map.of("maxExtensions", 100),
                "subAgentTimeoutSeconds", 86_400, "maxExtensions", 100, "settings", Map.of("maxExtensions", 100));
        f.send(rita, "PUT", "/api/me/tools", sneaky).andExpect(status().isNoContent());
        f.send(rita, "POST", "/api/me/password", Map.of("current", "x", "next", "y", "limits", Map.of("maxExtensions", 100)));
        assertTrue(f.users.find("rita").orElseThrow().limits().isEmpty());

        // an admin updating the user's other fields leaves the override alone
        Cookie admin = f.signIn("admin");
        f.send(admin, "PUT", PATH, Map.of("maxExtensions", 5)).andExpect(status().isOk());
        f.send(admin, "PUT", "/api/admin/users/rita", Map.of("name", "Rita R")).andExpect(status().isOk());
        assertEquals(5, f.users.find("rita").orElseThrow().limits().maxExtensions());
    }

    @Test
    void valuesOutsideTheGlobalRangesAreRefusedAndChangeNothing() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        f.send(admin, "PUT", PATH, Map.of("maxExtensions", 5)).andExpect(status().isOk());

        for (Map<String, Object> bad : List.<Map<String, Object>>of(
                Map.of("subAgentTimeoutSeconds", 0), Map.of("subAgentTimeoutSeconds", 86_401),
                Map.of("subAgentBatchTimeoutSeconds", -1), Map.of("subAgentBatchTimeoutSeconds", 86_401),
                Map.of("maxExtensions", 101), Map.of("maxExtensions", 0), Map.of("maxTurnsPerExtension", 1001),
                Map.of("maxTurnsPerExtension", 0), Map.of("maxExtensions", "3"), Map.of("maxExtensions", 1.5),
                Map.of("turnExtensionEnabled", "yes"), Map.of("bogus", 1))) {
            f.send(admin, "PUT", PATH, bad).andExpect(status().isBadRequest());
        }
        f.send(admin, "PUT", PATH, List.of(1)).andExpect(status().isBadRequest());
        f.send(admin, "PUT", "/api/admin/users/nobody/limits", Map.of("maxExtensions", 5)).andExpect(status().isNotFound());
        assertEquals(new UserLimits(null, null, null, 5, null, null), f.users.find("rita").orElseThrow().limits());

        f.send(admin, "PUT", PATH, Map.of("subAgentTimeoutSeconds", 86_400, "maxExtensions", 100,
                "maxTurnsPerExtension", 1000, "subAgentBatchTimeoutSeconds", 1)).andExpect(status().isOk());
    }

    @Test
    void theFileStoreRoundTripsAndIgnoresAStoredValueOutOfRange() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        UserLimits l = new UserLimits(30, 90, false, 2, 10, null);
        assertEquals(l, f.users.setLimits("rita", l).limits());
        assertEquals(l, f.users.find("rita").orElseThrow().limits());
        JsonNode file = new com.fasterxml.jackson.databind.ObjectMapper().readTree(dir.resolve("users/rita.json").toFile());
        assertEquals(30, file.path("limits").path("subAgentTimeoutSeconds").asInt());
        assertEquals("rita", f.users.find("rita").orElseThrow().id());

        Files.writeString(dir.resolve("users/rita.json"),
                "{\"name\":\"rita\",\"role\":\"guest\",\"credentials\":{},\"limits\":{\"maxExtensions\":5000}}");
        assertTrue(f.users.find("rita").orElseThrow().limits().isEmpty(), "the user stays readable, globals apply");
        assertThrows(java.util.NoSuchElementException.class, () -> f.users.setLimits("nobody", l));
    }

    @Test
    void theUsersPolicyCarriesTheOverrideAndResolutionIsOverrideThenGlobal() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        f.users.setLimits("rita", new UserLimits(45, null, null, null, 15, null));

        var policy = f.permissions.resolver(f.users, f.skills).resolve(new HarnessPrincipal("rita", Set.of("guest"), Map.of()));
        var other = f.permissions.resolver(f.users, f.skills).resolve(new HarnessPrincipal("gus", Set.of("guest"), Map.of()));
        assertEquals(new UserLimits(45, null, null, null, 15, null), policy.limits());
        assertTrue(other.limits().isEmpty());

        RunLimits global = RunLimits.defaults();
        RunLimits eff = policy.limits().over(global);
        assertEquals(java.time.Duration.ofSeconds(45), eff.subAgentTimeout());
        assertEquals(global.subAgentBatchTimeout(), eff.subAgentBatchTimeout());
        assertEquals(15, eff.maxTurnsPerExtension());
        assertEquals(global, other.limits().over(global));
    }
}
