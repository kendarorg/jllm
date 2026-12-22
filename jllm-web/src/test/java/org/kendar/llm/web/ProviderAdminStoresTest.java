package org.kendar.llm.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.auth.FileTokenStore;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.safety.ContentWarnings;
import org.kendar.llm.harness.session.InMemoryChatSessionStore;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.commons.admin.ProviderAdminApi;
import org.kendar.llm.web.config.RemoteFileConfigProvider;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlSettingsSink;
import org.kendar.llm.web.sql.SqlStores;
import org.kendar.llm.web.users.FileRoleRepository;
import org.kendar.llm.web.users.FileSkillRepository;
import org.kendar.llm.web.users.FileUserRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The provider administration writes the settings sink, in the file store and in the SQL store alike; the global
 * settings document stays as it was (read-only initial layer) and an old deployment keeps working.
 */
class ProviderAdminStoresTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path root;

    private SqlStores sql;

    @AfterEach
    void close() {
        if (sql != null) sql.close();
    }

    private VirtualConfigProvider config;
    private SettingsSink sink;
    private java.util.function.Supplier<SettingsSink> reopened;

    private void open(String store) {
        if (store.equals("sql")) {
            sql = SqlStores.open(SqlConfig.sqliteFile(root.resolve("t.db")), null);
            config = sql.config();
            sink = sql.settingsSink();
            reopened = () -> new SqlSettingsSink(sql.database());
        } else {
            config = new RemoteFileConfigProvider(root.resolve("config"), MAPPER, new FileSkillRepository(root));
            sink = new FileSettingsSink(root.resolve("stored-settings.json"));
            reopened = () -> new FileSettingsSink(root.resolve("stored-settings.json"));
        }
        config.envAllow(List.of("JLLM_*"));
    }

    private ProviderAdminApi api() throws Exception {
        Files.createDirectories(root.resolve("users"));
        Files.createDirectories(root.resolve("permissions"));
        var users = new FileUserRepository(root.resolve("users"), MAPPER,
                new FileRoleRepository(root.resolve("permissions"), MAPPER));
        AgentHarness harness = new AgentHarnessBuilder().modelClient(new ModelClient() {
                    @Override
                    public ModelResponse complete(ModelRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                        return "";
                    }
                }).sessionStore(new InMemoryChatSessionStore()).objectMapper(MAPPER).withoutStandardTools()
                .settings(HarnessSettings.empty()).tokenStore(new FileTokenStore(root.resolve("tokens"))).build();
        return new ProviderAdminApi(config, sink, harness, users, org.kendar.llm.cluster.Cluster.memory());
    }

    private HarnessSettings effective() {
        return HarnessSettingsLoader.loadLayered(sink.over(config.settings()), null, k -> null, null, null, w -> { },
                new ContentWarnings());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void writesGoToTheSinkAndSurviveAReopen(String store) throws Exception {
        open(store);
        var api = api();
        api.put("a", Map.of("type", "fake"), false);
        api.put("b", Map.of("type", "fake"), false);
        api.setOrder(List.of("b", "a"));
        api.setDefaultProvider("a");

        JsonNode stored = reopened.get().get("providers").orElseThrow();
        assertEquals(2, stored.size());
        assertEquals(1, stored.get(1).path("order").asInt());
        assertEquals("a", reopened.get().get("defaultProvider").orElseThrow().asText());
        assertTrue(config.settingsDocument().isEmpty(), "the global document is not written");
        assertEquals(List.of("a", "b"), effective().providers().stream().map(p -> p.name()).toList());
        assertEquals("a", effective().defaultProvider());

        api.delete("a", false);
        assertEquals(1, reopened.get().get("providers").orElseThrow().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "sql"})
    void anOldLayoutDeploymentMigratesOnTheFirstWrite(String store) throws Exception {
        open(store);
        config.putSettings(MAPPER.readTree("{\"smallModel\":true,\"providers\":[{\"name\":\"old\",\"type\":\"fake\"}],"
                + "\"defaultProvider\":\"old\"}"));
        var api = api();
        assertEquals(1, api.list().size(), "the old providers are listed");
        assertEquals("old", api.defaultProvider().get("defaultProvider"));
        assertTrue(sink.get("providers").isEmpty());

        api.put("new", Map.of("type", "fake"), false);

        assertEquals(2, sink.get("providers").orElseThrow().size(), "the whole effective list is written");
        assertEquals("old", sink.get("providers").orElseThrow().get(0).path("name").asText());
        assertEquals(1, config.settingsDocument().path("providers").size(), "the global layer is left alone");
        assertTrue(effective().smallModel(), "other global settings still apply");
        assertEquals(2, effective().providers().size());

        api.setDefaultProvider(null);
        assertNull(api.defaultProvider().get("defaultProvider"), "a stored value clears the initial default");
        assertNull(effective().defaultProvider());
    }
}
