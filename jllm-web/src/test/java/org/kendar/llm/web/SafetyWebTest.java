package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.UserLifecycle;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.web.WebauthFixture.json;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The runs kill switch (E21) and the disable user and active users tools (E27) through the real gate. */
class SafetyWebTest {

    @TempDir
    Path dir;

    @Test
    void runsDisabledRefusesNonAdminRunsWithAClearErrorAndTheAdminStillRuns() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        Cookie rita = f.signIn("rita");
        String chat = json(f.send(rita, "POST", "/api/chat", Map.of("title", "t"))).path("chatId").asText();
        String adminChat = json(f.send(admin, "POST", "/api/chat", Map.of("title", "a"))).path("chatId").asText();

        f.send(admin, "PUT", "/api/admin/runs", Map.of("disabled", true, "message", "cost spike")).andExpect(status().isOk());
        assertTrue(f.runsSwitch.disabled());
        assertTrue(f.audit.contains("runs.disable admin runs"), f.audit.toString());

        var refused = f.send(rita, "POST", "/api/chat/" + chat + "/messages", Map.of("text", "hello"))
                .andExpect(status().isServiceUnavailable());
        String msg = json(refused).path("error").asText();
        assertTrue(msg.contains("Runs are disabled") && msg.contains("cost spike"), msg);
        f.send(rita, "POST", "/api/chat/" + chat + "/steer", Map.of("text", "x")).andExpect(status().isServiceUnavailable());
        f.get(rita, "/api/chat/" + chat).andExpect(status().isOk()); // chats stay readable
        // a slash command is not a run
        f.send(rita, "POST", "/api/chat/" + chat + "/messages", Map.of("text", "/help")).andExpect(status().isOk());
        // an administrator is not refused by the switch (the run itself needs a model: any answer but 503)
        assertNotEquals(503, f.send(admin, "POST", "/api/chat/" + adminChat + "/messages", Map.of("text", "hi"))
                .andReturn().getResponse().getStatus());

        // non-admins cannot flip it
        f.send(rita, "PUT", "/api/admin/runs", Map.of("disabled", false)).andExpect(status().isForbidden());
        f.send(admin, "PUT", "/api/admin/runs", Map.of("disabled", "yes")).andExpect(status().isBadRequest());
        f.send(admin, "PUT", "/api/admin/runs", Map.of("disabled", false)).andExpect(status().isOk());
        assertTrue(f.audit.contains("runs.enable admin runs"));
        assertNotEquals(503, f.send(rita, "POST", "/api/chat/" + chat + "/messages", Map.of("text", "hello"))
                .andReturn().getResponse().getStatus());
    }

    @Test
    void disablingAUserBlocksSignInEndsTheSessionRunsTheRevokeStepsAndKeepsTheData() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        List<String> stopped = new ArrayList<>();
        f.lifecycle.register("sandbox-stop", UserLifecycle.Phase.REVOKE, stopped::add);
        Cookie admin = f.signIn("admin");
        Cookie rita = f.signIn("rita");
        String chat = json(f.send(rita, "POST", "/api/chat", Map.of("title", "t"))).path("chatId").asText();
        f.get(rita, "/api/me").andExpect(status().isOk());

        var r = json(f.send(admin, "POST", "/api/admin/users/rita/disable", Map.of("reason", "abuse")));
        assertTrue(r.path("disabled").asBoolean());
        assertTrue(r.path("complete").asBoolean(), r.toString());
        assertTrue(r.path("steps").asText().contains("sandbox-stop ok"), r.toString());
        assertEquals(List.of("rita"), stopped);
        assertTrue(f.audit.stream().anyMatch(a -> a.startsWith("user.disable admin rita")), f.audit.toString());

        // the old session is dead, the sign-in refused, the data is still there
        f.get(rita, "/api/me").andExpect(status().isUnauthorized());
        f.login("rita", org.kendar.llm.web.commons.auth.PasswordHasher.defaultPassword("rita")).andExpect(status().isForbidden());
        assertTrue(f.users.find("rita").isPresent());
        assertFalse(f.harness.sessions().list("rita").isEmpty());

        // the other users are not touched; no self disable; unknown user
        f.get(admin, "/api/me").andExpect(status().isOk());
        f.send(admin, "POST", "/api/admin/users/admin/disable", Map.of()).andExpect(status().isConflict());
        f.send(admin, "POST", "/api/admin/users/nobody/disable", Map.of()).andExpect(status().isNotFound());
        f.send(f.signIn("gus"), "POST", "/api/admin/users/rita/disable", Map.of()).andExpect(status().isForbidden());

        // enable: sign-in works again
        assertTrue(json(f.send(admin, "POST", "/api/admin/users/rita/enable", Map.of())).path("wasDisabled").asBoolean());
        assertTrue(f.audit.stream().anyMatch(a -> a.startsWith("user.enable admin rita")));
        f.login("rita", org.kendar.llm.web.commons.auth.PasswordHasher.defaultPassword("rita")).andExpect(status().isOk());

        // a deleted user takes the flag with them
        f.send(admin, "POST", "/api/admin/users/gus/disable", Map.of());
        assertTrue(f.disabledUsers.isDisabled("gus"));
        f.send(admin, "DELETE", "/api/admin/users/gus", null).andExpect(status().isNoContent());
        assertFalse(f.disabledUsers.isDisabled("gus"));
    }

    @Test
    void activeUsersListRunsLastSeenLimitHitsAndSpend() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        Cookie rita = f.signIn("rita");
        f.send(admin, "PUT", "/api/admin/roles/reader/settings/limits", Map.of("requestsPerMinute", 3)).andExpect(status().isOk());
        for (int i = 0; i < 5; i++) f.get(rita, "/api/me/limits");
        var now = java.time.Instant.now();
        f.spend.add("rita", org.kendar.llm.harness.identity.CostBudget.Period.DAY.key(now), 1.25, 0);
        f.spend.add("rita", org.kendar.llm.harness.identity.CostBudget.Period.MONTH.key(now), 1.25, 0);

        JsonNode list = json(f.get(admin, "/api/admin/active-users"));
        JsonNode rita1 = null;
        for (JsonNode u : list.path("users")) if (u.path("id").asText().equals("rita")) rita1 = u;
        assertNotNull(rita1, list.toString());
        assertNotNull(rita1.get("lastSeen").textValue());
        assertTrue(rita1.path("limitHits").path("total").asInt() >= 2, rita1.toString());
        assertTrue(rita1.path("limitHits").path("byKey").has("requestsPerMinute"));
        assertEquals(1.25, rita1.path("spendDayUsd").asDouble(), 1e-9);
        assertEquals(1.25, rita1.path("spendMonthUsd").asDouble(), 1e-9);
        assertEquals(0, rita1.path("runs").asInt());
        assertFalse(rita1.path("disabled").asBoolean());
        assertTrue(list.path("total").asInt() >= 3);

        f.send(admin, "POST", "/api/admin/users/rita/disable", Map.of("reason", "x")).andExpect(status().isOk());
        list = json(f.get(admin, "/api/admin/active-users?limit=1"));
        assertEquals(1, list.path("users").size());
        f.get(rita, "/api/admin/active-users").andExpect(status().isUnauthorized()); // disabled: no session at all
    }
}
