package org.kendar.llm.harness.llm;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LiteLlmProvisionerTest {
    private static final ObjectMapper M = new ObjectMapper();
    private static final LiteLlmLimits LIMITS = new LiteLlmLimits(10.0, "30d", 60, 1000, List.of("m1"), null);

    private FakeLiteLlmAdmin fake;
    private AdminLiteLlmKeyProvisioner prov;
    private LiteLlmAdminClient admin;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void start() {
        fake = new FakeLiteLlmAdmin();
        admin = new LiteLlmAdminClient(fake.url(), FakeLiteLlmAdmin.MASTER, M);
        prov = new AdminLiteLlmKeyProvisioner(admin);
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterEach
    void stop() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
        fake.close();
    }

    @Test
    void createSendsAliasUserLimitsAndMetadata() {
        var p = prov.create("u1", "dev", LIMITS);
        assertTrue(p.created());
        assertEquals(fake.keysByAlias.get("u1"), p.key());
        var body = fake.bodies.get(p.key());
        assertEquals("u1", body.path("key_alias").asText());
        assertEquals("u1", body.path("user_id").asText());
        assertEquals(10.0, body.path("max_budget").asDouble());
        assertEquals("30d", body.path("budget_duration").asText());
        assertEquals(60, body.path("rpm_limit").asInt());
        assertEquals("m1", body.path("models").path(0).asText());
        assertEquals("dev", body.path("metadata").path("jllm_role").asText());
        assertFalse(body.has("team_id"));
    }

    @Test
    void createIsIdempotentByReplacingTheKey() {
        String first = prov.create("u1", "dev", LIMITS).key();
        String second = prov.create("u1", "dev", LIMITS).key();
        assertNotEquals(first, second);
        assertEquals(1, fake.keysByAlias.size());
        assertEquals(second, fake.keysByAlias.get("u1"));
        assertFalse(fake.bodies.containsKey(first));
    }

    @Test
    void aConflictIsRecognisedByLookupNotByErrorText() {
        prov.create("u1", "dev", LIMITS);
        fake.conflictText = "doublon"; // no word of the old text in it
        fake.requests.clear();
        String second = prov.create("u1", "dev", LIMITS).key();
        assertEquals(second, fake.keysByAlias.get("u1"));
        assertTrue(fake.requests.contains("GET /key/list"), fake.requests.toString());
        assertTrue(fake.requests.contains("POST /key/delete"), fake.requests.toString());
    }

    @Test
    void aRefusalMentioningAliasIsNotAConflictWhenTheAliasIsFree() {
        fake.generateRefusal = "{\"error\":{\"message\":\"key_alias is too long\"}}";
        fake.requests.clear();
        var e = assertThrows(LiteLlmAdminClient.AdminException.class, () -> prov.create("u9", "dev", LIMITS));
        assertEquals(400, e.status());
        assertTrue(fake.requests.contains("GET /key/list"), "looked up");
        assertFalse(fake.requests.contains("POST /key/delete"), "nothing deleted: the alias is free");
        assertEquals(1, fake.requests.stream().filter("POST /key/generate"::equals).count(), "no retry");
    }

    @Test
    void aFailingLookupIsAFailure() {
        prov.create("u1", "dev", LIMITS);
        fake.listStatus = 500;
        var e = assertThrows(LiteLlmAdminClient.AdminException.class, () -> prov.create("u1", "dev", LIMITS));
        assertEquals(500, e.status());
        assertTrue(e.getMessage().contains("key list"), e.getMessage());
    }

    @Test
    void updateChangesLimitsAndClearsTheUnsetOnes() {
        String key = prov.create("u1", "dev", LIMITS).key();
        prov.update("u1", key, new LiteLlmLimits(null, null, 5, null, null, null));
        var body = fake.bodies.get(key);
        assertEquals(5, body.path("rpm_limit").asInt());
        assertTrue(body.has("max_budget"));
        assertTrue(body.path("max_budget").isNull());
    }

    @Test
    void syncUpdatesKnownKeyAndRecreatesLostOne() {
        assertTrue(prov.sync("u1", "dev", null, LIMITS).created());
        String key = fake.keysByAlias.get("u1");
        var same = prov.sync("u1", "dev", key, LIMITS);
        assertFalse(same.created());
        assertEquals(key, same.key());
        var lost = prov.sync("u1", "dev", "sk-gone", LIMITS);
        assertTrue(lost.created());
        assertEquals(fake.keysByAlias.get("u1"), lost.key());
    }

    @Test
    void deleteRemovesTheKeyAndMissingIsFine() {
        prov.create("u1", "dev", LIMITS);
        prov.delete("u1");
        assertTrue(fake.keysByAlias.isEmpty());
        assertDoesNotThrow(() -> prov.delete("u1"));
    }

    @Test
    void userInfoReadsSpendBudgetAndReset() {
        prov.create("u1", "dev", LIMITS);
        var info = admin.userInfo("u1").orElseThrow();
        assertEquals(2.25, info.spend());
        assertEquals(10.0, info.maxBudget());
        assertEquals(Instant.parse("2026-12-31T00:00:00Z"), info.resetsAt());
        assertTrue(admin.userInfo("nobody").isEmpty());
    }

    @Test
    void secretsNeverReachLogsOrMessages() {
        String key = prov.create("u1", "dev", LIMITS).key();
        fake.failStatus = 500;
        var e = assertThrows(LiteLlmAdminClient.AdminException.class, () -> prov.update("u1", key, LIMITS));
        assertEquals(500, e.status());
        assertFalse(e.getMessage().contains(FakeLiteLlmAdmin.MASTER));
        assertFalse(e.getMessage().contains(key));
        assertFalse(admin.toString().contains(FakeLiteLlmAdmin.MASTER));
        fake.failStatus = 0;
        assertFalse(prov.create("u2", "dev", LIMITS).toString().contains("sk-user"));
        var wrong = new AdminLiteLlmKeyProvisioner(new LiteLlmAdminClient(fake.url(), "sk-wrong", M));
        var bad = assertThrows(LiteLlmAdminClient.AdminException.class, () -> wrong.create("u3", "dev", LIMITS));
        assertEquals(401, bad.status());
        for (ILoggingEvent ev : logs.list) {
            String m = ev.getFormattedMessage();
            assertFalse(m.contains(FakeLiteLlmAdmin.MASTER) || m.contains(key) || m.contains("sk-wrong"), m);
        }
    }
}
