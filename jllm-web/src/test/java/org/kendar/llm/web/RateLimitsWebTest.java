package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.web.WebauthFixture.json;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The role limits through the real gate, chat API, admin API and sign-in. */
class RateLimitsWebTest {

    @TempDir
    Path dir;

    private static final String LIMITS = "/api/me/limits";

    private static void setLimits(WebauthFixture f, Cookie admin, String role, Map<String, Object> limits) throws Exception {
        f.send(admin, "PUT", "/api/admin/roles/" + role + "/settings/limits", limits).andExpect(status().isOk());
    }

    @Test
    void requestsPerMinuteAreCountedPerUserOfTheRoleAndAnswer429() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        f.user("ria", "reader");
        Cookie admin = f.signIn("admin");
        Cookie rita = f.signIn("rita");
        Cookie ria = f.signIn("ria");
        f.get(rita, LIMITS).andExpect(status().isOk()); // no limits yet
        setLimits(f, admin, "reader", Map.of("requestsPerMinute", 3));

        for (int i = 0; i < 3; i++) f.get(rita, LIMITS).andExpect(status().isOk());
        var refused = f.get(rita, LIMITS).andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
        JsonNode body = json(refused);
        assertEquals("rate_limited", body.path("error").asText());
        assertEquals("requestsPerMinute", body.path("limit").asText());
        assertTrue(body.path("retryAfter").asInt() >= 1);
        assertEquals(String.valueOf(body.path("retryAfter").asInt()),
                refused.andReturn().getResponse().getHeader("Retry-After"));
        assertEquals(3, body.size(), body.toString());

        f.get(ria, LIMITS).andExpect(status().isOk()); // the same role, her own allowance
        f.get(admin, LIMITS).andExpect(status().isOk()); // another role

        // the event, once, whatever the number of refused requests
        for (int i = 0; i < 5; i++) f.get(rita, LIMITS).andExpect(status().isTooManyRequests());
        assertEquals(1, f.audit.stream().filter(a -> a.equals("limit.hit rita rita")).count(), f.audit.toString());

        // a role change applies at the next request: lifted, then another role
        setLimits(f, admin, "reader", Map.of());
        f.get(rita, LIMITS).andExpect(status().isOk());
        setLimits(f, admin, "reader", Map.of("requestsPerMinute", 1));
        f.user("rita", "guest");
        for (int i = 0; i < 5; i++) f.get(rita, LIMITS).andExpect(status().isOk());
    }

    @Test
    void theLimitsEndpointShowsLimitsAndUsage() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        Cookie rita = f.signIn("rita");
        setLimits(f, admin, "reader", Map.of("requestsPerMinute", 10, "chats", 2));
        f.send(rita, "POST", "/api/chat", Map.of()).andExpect(status().isOk());
        JsonNode v = json(f.get(rita, LIMITS).andExpect(status().isOk()));
        assertEquals(10, v.path("limits").path("requestsPerMinute").asInt());
        assertEquals(2, v.path("limits").path("chats").asInt());
        assertEquals(0, v.path("limits").path("runsPerHour").asInt());
        assertEquals(1, v.path("usage").path("chats").path("used").asInt());
        assertTrue(v.path("usage").path("requestsPerMinute").path("used").asInt() >= 2);
        f.mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(LIMITS))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void chatCreateStopsAtTheChatLimit() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        Cookie rita = f.signIn("rita");
        setLimits(f, admin, "reader", Map.of("chats", 2));
        f.send(rita, "POST", "/api/chat", Map.of()).andExpect(status().isOk());
        f.send(rita, "POST", "/api/chat", Map.of()).andExpect(status().isOk());
        JsonNode body = json(f.send(rita, "POST", "/api/chat", Map.of()).andExpect(status().isTooManyRequests())
                .andExpect(header().doesNotExist("Retry-After")));
        assertEquals("rate_limited", body.path("error").asText());
        assertEquals("chats", body.path("limit").asText());
        assertEquals(0, body.path("retryAfter").asInt());
    }

    @Test
    void aBadLimitsSettingIsRefusedOnSave() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        Cookie admin = f.signIn("admin");
        for (Object bad : new Object[]{Map.of("requestsPerMinute", -1), Map.of("bogus", 1),
                Map.of("chats", 1.5), Map.of("chats", "many")}) {
            f.send(admin, "PUT", "/api/admin/roles/reader/settings/limits", bad).andExpect(status().isBadRequest());
        }
        assertNull(f.permissions.role("reader").orElseThrow().settings().get("limits"));
        setLimits(f, admin, "reader", Map.of("chats", 4, "runsPerHour", 0));
        assertEquals("{\"chats\":4}", f.permissions.role("reader").orElseThrow().settings().get("limits").toString());
    }

    @Test
    void theAnonymousLimitIsPerAddressOnTheSignInEndpoint() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        f.anonymousLimit(2);
        f.login("rita", "wrong").andExpect(status().isUnauthorized());
        f.login("rita", "wrong").andExpect(status().isUnauthorized());
        JsonNode body = json(f.login("rita", "wrong").andExpect(status().isTooManyRequests()));
        assertEquals("rate_limited", body.path("error").asText());
        assertEquals("anonymousPerMinute", body.path("limit").asText());
    }

    @Test
    void withoutTheSettingTheSignInIsNotLimited() throws Exception {
        WebauthFixture f = new WebauthFixture(dir);
        // a login id locks after 3 failures (LoginThrottle): one id per attempt
        for (int i = 0; i < 20; i++) f.login("nobody" + i, "wrong").andExpect(status().isUnauthorized());
    }
}
