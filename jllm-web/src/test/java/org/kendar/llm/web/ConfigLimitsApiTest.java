package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.auth.RunLimits;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.harness.settings.GlobalLimits;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.admin.ConfigAdminApi;
import org.kendar.llm.web.commons.admin.StoredLimits;
import org.kendar.llm.web.config.RemoteFileConfigProvider;
import org.kendar.llm.web.users.FileSkillRepository;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** The limits editor of the admin API: sub-agent timeouts and the turn extension, kept in the settings sink. */
class ConfigLimitsApiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    private ConfigAdminApi api;
    private RemoteFileConfigProvider config;
    private FileSettingsSink sink;

    @BeforeEach
    void setUp() {
        SkillRepository skills = new FileSkillRepository(root);
        config = new RemoteFileConfigProvider(root.resolve("config"), MAPPER, skills);
        sink = new FileSettingsSink(root.resolve("stored-settings.json"));
        api = new ConfigAdminApi(config, sink);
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
        assertEquals(MAPPER.readTree("{\"maxParallel\":2}"), doc.path("execution"), "the document is not written");
        assertFalse(doc.has("loop"));
        JsonNode ex = sink.get("execution").orElseThrow();
        assertEquals(2, ex.path("maxParallel").asInt(), "the first write copies the section of the document");
        assertEquals(600, ex.path("subAgentBatchTimeoutSeconds").asInt());
        assertEquals(5, sink.get("loop").orElseThrow().path("turnExtension").path("maxExtensions").asInt());
        assertEquals(2, api.settings().path("execution").path("maxParallel").asInt());
        assertEquals(120, api.settings().path("execution").path("subAgentTimeoutSeconds").asInt());
    }

    @Test
    void absentKeepsAndNullClears() throws Exception {
        api.putLimits(json("{\"subAgentTimeoutSeconds\":120,\"turnExtension\":{\"enabled\":true,\"maxExtensions\":5}}"));
        api.putLimits(json("{\"turnExtension\":{\"maxExtensions\":null}}"));
        assertEquals(120, sink.get("execution").orElseThrow().path("subAgentTimeoutSeconds").asInt());
        assertTrue(sink.get("loop").orElseThrow().path("turnExtension").path("enabled").asBoolean());
        assertFalse(sink.get("loop").orElseThrow().path("turnExtension").has("maxExtensions"));
        api.putLimits(json("{\"subAgentTimeoutSeconds\":null,\"turnExtension\":null}"));
        assertTrue(sink.get("execution").isEmpty());
        assertTrue(sink.get("loop").isEmpty());
        assertTrue(config.settingsDocument().isEmpty());
    }

    @Test
    void limitsOfTheDocumentAreTheInitialValueAndNullHidesThem() throws Exception {
        config.putSettings(json("{\"execution\":{\"subAgentTimeoutSeconds\":60,\"maxParallel\":3},"
                + "\"loop\":{\"turnExtension\":{\"enabled\":true,\"maxExtensions\":4}}}"));
        assertEquals(60, api.limits().get("subAgentTimeoutSeconds"));
        assertEquals(4, ((Map<?, ?>) api.limits().get("turnExtension")).get("maxExtensions"));

        api.putLimits(json("{\"subAgentTimeoutSeconds\":null,\"turnExtension\":{\"maxExtensions\":null}}"));
        Map<String, Object> l = api.limits();
        assertNull(l.get("subAgentTimeoutSeconds"), "cleared although the document sets it");
        assertNull(((Map<?, ?>) l.get("turnExtension")).get("maxExtensions"));
        assertEquals(true, ((Map<?, ?>) l.get("turnExtension")).get("enabled"));
        assertEquals(60, config.settingsDocument().path("execution").path("subAgentTimeoutSeconds").asInt(),
                "the document is only read");
        // the harness merges the stored section per key over the document: the null hides the value of the document
        RunLimits run = GlobalLimits.of(new StoredLimits(config, sink).overlay(config.settingsDocument()));
        assertEquals(RunLimits.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS, run.subAgentTimeout().toSeconds());
        assertTrue(run.turnExtensionEnabled());
        assertEquals(3, api.settings().path("execution").path("maxParallel").asInt());
        assertFalse(api.settings().path("execution").has("subAgentTimeoutSeconds"));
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
        assertTrue(sink.sections().isEmpty());
    }

    @Test
    void limitsOfTheDocumentAreReadBack() throws Exception {
        api.putLimits(json("{\"subAgentTimeoutSeconds\":86400,\"turnExtension\":{\"maxTurnsPerExtension\":1000}}"));
        Map<String, Object> l = api.limits();
        assertEquals(86400, l.get("subAgentTimeoutSeconds"));
        assertNull(l.get("subAgentBatchTimeoutSeconds"));
        assertEquals(1000, ((Map<?, ?>) l.get("turnExtension")).get("maxTurnsPerExtension"));
    }

    @Test
    void wholeSettingsPutSendsProvidersToTheSink() throws Exception {
        var sink = new FileSettingsSink(root.resolve("s2.json"));
        var a = new ConfigAdminApi(config, sink);
        JsonNode out = a.putSettings(json("{\"smallModel\":true,\"providers\":[{\"name\":\"p\",\"type\":\"fake\"}]}"));
        assertEquals(1, sink.get("providers").orElseThrow().size());
        assertFalse(config.settingsDocument().has("providers"));
        assertEquals(1, out.path("providers").size(), "the read shows the stored providers");
        a.putSettings(json("{\"smallModel\":true}"));
        assertTrue(sink.get("providers").isEmpty());
    }

    @Test
    void wholeSettingsPutSendsLimitsToTheSink() throws Exception {
        JsonNode out = api.putSettings(json("{\"smallModel\":true,\"execution\":{\"subAgentTimeoutSeconds\":30},"
                + "\"loop\":{\"maxTurns\":7}}"));
        assertFalse(config.settingsDocument().has("execution"));
        assertFalse(config.settingsDocument().has("loop"));
        assertEquals(30, sink.get("execution").orElseThrow().path("subAgentTimeoutSeconds").asInt());
        assertEquals(7, sink.get("loop").orElseThrow().path("maxTurns").asInt());
        assertEquals(30, out.path("execution").path("subAgentTimeoutSeconds").asInt(), "the read shows the stored limits");
        assertEquals(30, api.limits().get("subAgentTimeoutSeconds"));
        api.putSettings(json("{\"smallModel\":true}"));
        assertTrue(sink.get("execution").isEmpty());
        assertTrue(sink.get("loop").isEmpty());
        JsonNode bad = json("{\"loop\":3}");
        assertEquals(400, assertThrows(ApiException.class, () -> api.putSettings(bad)).status());
    }

    @Test
    void aFailedSinkWriteLeavesEverythingAsItWas() throws Exception {
        api.putSettings(json("{\"smallModel\":true,\"providers\":[{\"name\":\"p\",\"type\":\"fake\"}],"
                + "\"execution\":{\"maxParallel\":2}}"));
        JsonNode docBefore = config.settingsDocument();
        var sectionsBefore = sink.sections();
        var a = new ConfigAdminApi(config, new FailingSink(sink, "loop"));
        JsonNode body = json("{\"smallModel\":false,\"providers\":[],\"defaultProvider\":\"q\","
                + "\"execution\":{\"maxParallel\":5},\"loop\":{\"maxTurns\":3}}");
        var e = assertThrows(IllegalStateException.class, () -> a.putSettings(body));
        assertEquals("store down", e.getMessage());
        assertEquals(docBefore, config.settingsDocument(), "the document is put back");
        assertEquals(sectionsBefore, sink.sections(), "the sections are put back");

        // the limits editor writes two sections: the first is undone when the second fails
        var limitsBefore = api.limits();
        JsonNode limits = json("{\"subAgentTimeoutSeconds\":9,\"turnExtension\":{\"enabled\":true}}");
        assertThrows(IllegalStateException.class, () -> a.putLimits(limits));
        assertEquals(sectionsBefore, sink.sections());
        assertEquals(limitsBefore, api.limits());
    }

    /** A sink that fails to store one section, else writes through to another. */
    private record FailingSink(SettingsSink inner, String failOn) implements SettingsSink {
        @Override
        public Optional<JsonNode> get(String section) {
            return inner.get(section);
        }

        @Override
        public Map<String, JsonNode> sections() {
            return inner.sections();
        }

        @Override
        public void put(String section, JsonNode value) {
            if (section.equals(failOn)) throw new IllegalStateException("store down");
            inner.put(section, value);
        }

        @Override
        public boolean remove(String section) {
            return inner.remove(section);
        }

        @Override
        public void reload() {
            inner.reload();
        }

        @Override
        public void onChange(Consumer<Map<String, JsonNode>> listener) {
            inner.onChange(listener);
        }

        @Override
        public String origin() {
            return "failing";
        }
    }
}
