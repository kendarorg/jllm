package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.auth.FlowToolSwitches;
import org.kendar.llm.web.commons.users.UserFlowToolSwitches;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.web.WebauthFixture.json;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The tools a user switched off per flow: kept in the user file, edited through the service, read by the admin. */
class UserFlowToolsTest {

    @TempDir
    Path dir;

    @Test
    void theSwitchesLiveInTheUserFileAndAreReadBackThroughTheService() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        var service = new UserFlowToolSwitches(f.users);

        service.setDisabled("rita", "personal/mine", List.of("bash", "google_*", "bash"));
        service.setDisabled("rita", "global/shared", List.of("grep"));
        assertEquals(List.of("bash", "google_*"), service.disabled("rita", "personal/mine"));
        assertEquals(List.of(), service.disabled("rita", "personal/other"));
        assertEquals(List.of(), service.disabled("nobody", "personal/mine"));
        assertEquals(new FlowToolSwitches(Map.of("personal/mine", List.of("bash", "google_*"),
                "global/shared", List.of("grep"))), f.users.find("rita").orElseThrow().flowTools());
        assertTrue(Files.readString(dir.resolve("users/rita.json")).contains("flowTools"));

        service.forget(null, "global/shared");
        assertEquals(List.of(), service.disabled("rita", "global/shared"));
        service.setDisabled("rita", "personal/mine", List.of());
        assertTrue(f.users.find("rita").orElseThrow().flowTools().isEmpty());
        assertFalse(Files.readString(dir.resolve("users/rita.json")).contains("flowTools"), "nothing is stored when empty");

        assertThrows(IllegalArgumentException.class, () -> service.setDisabled("rita", "mine", List.of("a")));
        assertThrows(IllegalArgumentException.class, () -> service.setDisabled("rita", "personal/mine", List.of("x".repeat(201))));
        assertThrows(IllegalArgumentException.class, () -> service.setDisabled("nobody", "personal/mine", List.of("a")));
    }

    @Test
    void aStoredValueThatIsNotValidIsIgnoredAndTheUserStaysReadable() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Path file = dir.resolve("users/rita.json");
        com.fasterxml.jackson.databind.node.ObjectNode n = (com.fasterxml.jackson.databind.node.ObjectNode)
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(Files.readString(file));
        n.putObject("flowTools").putArray("bad key").add("x");
        Files.writeString(file, n.toString());
        assertTrue(f.users.find("rita").orElseThrow().flowTools().isEmpty());
    }

    @Test
    void theAdminSeesWhatEachUserSwitchedOffButNoEndpointOfTheAdminWritesIt() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        new UserFlowToolSwitches(f.users).setDisabled("rita", "personal/mine", List.of("bash"));
        Cookie admin = f.signIn("admin");
        JsonNode list = json(f.get(admin, "/api/admin/users").andExpect(status().isOk()));
        for (JsonNode u : list) {
            assertEquals("rita".equals(u.path("id").asText()) ? "bash" : null,
                    u.path("flowTools").path("personal/mine").path(0).asText(null), u.toString());
        }
    }
}
