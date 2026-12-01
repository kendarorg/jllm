package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.admin.ConfigAdminApi;
import org.kendar.llm.web.config.RemoteFileConfigProvider;
import org.kendar.llm.web.users.FileSkillRepository;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The limits editor of the admin API: sub-agent timeouts and the turn extension, kept in the settings document. */
class ConfigLimitsApiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    private ConfigAdminApi api;
    private RemoteFileConfigProvider config;

    @BeforeEach
    void setUp() {
        SkillRepository skills = new FileSkillRepository(root);
        config = new RemoteFileConfigProvider(root.resolve("config"), MAPPER, skills);
        api = new ConfigAdminApi(config);
    }

    private JsonNode json(String s) throws Exception {
        return MAPPER.readTree(s);
    }

    private int status(String body) throws Exception {
        JsonNode b = json(body);
        return assertThrows(ApiException.class, () -> api.putLimits(b)).status();
    }

    @Test
    void emptyDocumentShowsDefaults() {
        Map<String, Object> l = api.limits();
        assertNull(l.get("subAgentTimeoutSeconds"));
        assertEquals(900, ((Map<?, ?>) l.get("defaults")).get("subAgentTimeoutSeconds"));
        assertEquals(1800, ((Map<?, ?>) l.get("defaults")).get("subAgentBatchTimeoutSeconds"));
    }

    @Test
    void savesAndKeepsOtherSettings() throws Exception {
        config.putSettings(json("{\"smallModel\":true,\"execution\":{\"maxParallel\":2}}"));
        Map<String, Object> r = api.putLimits(json("{\"subAgentTimeoutSeconds\":120,\"subAgentBatchTimeoutSeconds\":600,"
                + "\"turnExtension\":{\"enabled\":true,\"maxExtensions\":5,\"maxTurnsPerExtension\":40}}"));
        assertEquals(120, r.get("subAgentTimeoutSeconds"));
        JsonNode doc = config.settingsDocument();
        assertTrue(doc.path("smallModel").asBoolean());
        assertEquals(2, doc.path("execution").path("maxParallel").asInt());
        assertEquals(600, doc.path("execution").path("subAgentBatchTimeoutSeconds").asInt());
        assertEquals(5, doc.path("loop").path("turnExtension").path("maxExtensions").asInt());
    }

    @Test
    void absentKeepsAndNullClears() throws Exception {
        api.putLimits(json("{\"subAgentTimeoutSeconds\":120,\"turnExtension\":{\"enabled\":true,\"maxExtensions\":5}}"));
        api.putLimits(json("{\"turnExtension\":{\"maxExtensions\":null}}"));
        assertEquals(120, config.settingsDocument().path("execution").path("subAgentTimeoutSeconds").asInt());
        assertTrue(config.settingsDocument().path("loop").path("turnExtension").path("enabled").asBoolean());
        assertFalse(config.settingsDocument().path("loop").path("turnExtension").has("maxExtensions"));
        api.putLimits(json("{\"subAgentTimeoutSeconds\":null,\"turnExtension\":null}"));
        assertFalse(config.settingsDocument().has("execution"));
        assertFalse(config.settingsDocument().has("loop"));
    }

    @Test
    void invalidValuesAreRefusedAndNothingIsSaved() throws Exception {
        assertEquals(400, status("{\"subAgentTimeoutSeconds\":0}"));
        assertEquals(400, status("{\"subAgentTimeoutSeconds\":-5}"));
        assertEquals(400, status("{\"subAgentTimeoutSeconds\":86401}"));
        assertEquals(400, status("{\"subAgentBatchTimeoutSeconds\":1.5}"));
        assertEquals(400, status("{\"subAgentBatchTimeoutSeconds\":\"10\"}"));
        assertEquals(400, status("{\"subAgentTimeoutSeconds\":99999999999}"));
        assertEquals(400, status("{\"turnExtension\":{\"maxExtensions\":0}}"));
        assertEquals(400, status("{\"turnExtension\":{\"maxExtensions\":101}}"));
        assertEquals(400, status("{\"turnExtension\":{\"maxTurnsPerExtension\":1001}}"));
        assertEquals(400, status("{\"turnExtension\":{\"enabled\":\"yes\"}}"));
        assertEquals(400, status("{\"turnExtension\":{\"bogus\":1}}"));
        assertEquals(400, status("{\"turnExtension\":3}"));
        assertEquals(400, status("{\"bogus\":1}"));
        assertEquals(400, status("[1]"));
        assertThrows(ApiException.class, () -> api.putLimits(null));
        assertTrue(config.settingsDocument().isEmpty());
    }

    @Test
    void limitsOfTheDocumentAreReadBack() throws Exception {
        api.putLimits(json("{\"subAgentTimeoutSeconds\":86400,\"turnExtension\":{\"maxTurnsPerExtension\":1000}}"));
        Map<String, Object> l = api.limits();
        assertEquals(86400, l.get("subAgentTimeoutSeconds"));
        assertNull(l.get("subAgentBatchTimeoutSeconds"));
        assertEquals(1000, ((Map<?, ?>) l.get("turnExtension")).get("maxTurnsPerExtension"));
    }
}
