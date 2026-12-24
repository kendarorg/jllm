package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.draft.WizardChoices;

import java.nio.file.Files;
import java.util.List;
import java.nio.file.Path;
import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GroupsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;

    private DraftService drafts;

    @BeforeEach
    void startDraft() {
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, null, false));
    }

    /** A path as a JSON string value: backslashes of Windows paths escaped. */
    private static String esc(Path path) {
        return path.toString().replace("\\", "\\\\");
    }

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    @Test
    void providersRoundTripAndReopenPrefilled() throws Exception {
        ProviderGroup group = new ProviderGroup();
        group.put(drafts, json("{\"providers\":["
                + "{\"name\":\"claude\",\"type\":\"anthropic\",\"apiKey\":\"${ANTHROPIC_API_KEY}\",\"model\":\"claude-sonnet-5-5\"},"
                + "{\"name\":\"local\",\"type\":\"ollama\",\"model\":\"llama3.1\"}],"
                + "\"defaultProvider\":\"local\"}"));

        JsonNode reopened = group.get(drafts);

        assertEquals(2, reopened.get("providers").size());
        assertEquals("${ANTHROPIC_API_KEY}", reopened.get("providers").get(0).get("apiKey").asText());
        assertEquals("local", reopened.get("defaultProvider").asText());
    }

    @Test
    void twoProvidersNeedAnExplicitDefault() throws Exception {
        String twoWithoutDefault = "{\"providers\":["
                + "{\"name\":\"a\",\"type\":\"ollama\"},{\"name\":\"b\",\"type\":\"ollama\"}]}";

        assertThrows(SetupException.class, () -> new ProviderGroup().put(drafts, json(twoWithoutDefault)));
    }

    @Test
    void providerKeepsThinkingLevelAndLiteLlmCacheControl() throws Exception {
        new ProviderGroup().put(drafts, json("{\"providers\":[{\"name\":\"proxy\",\"type\":\"litellm\","
                + "\"thinking\":\"high\",\"cacheControl\":true}]}"));

        JsonNode stored = drafts.sections().get("providers").get(0);
        assertEquals("high", stored.get("thinking").asText());
        assertTrue(stored.get("cacheControl").asBoolean());
        assertThrows(SetupException.class, () -> new ProviderGroup().put(drafts,
                json("{\"providers\":[{\"name\":\"local\",\"type\":\"ollama\",\"cacheControl\":true}]}")));
        assertThrows(SetupException.class, () -> new ProviderGroup().put(drafts,
                json("{\"providers\":[{\"name\":\"local\",\"type\":\"ollama\",\"thinking\":\"huge\"}]}")));
    }

    @Test
    void singleProviderBecomesTheDefault() throws Exception {
        new ProviderGroup().put(drafts, json("{\"providers\":[{\"name\":\"only\",\"type\":\"ollama\"}]}"));

        assertEquals("only", drafts.sections().get("defaultProvider").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"providers\":[{\"name\":\"x\",\"type\":\"openai\",\"apiKey\":\"sk-live-123\"}]}",
            "{\"providers\":[{\"name\":\"x\",\"type\":\"openai\",\"headers\":{\"Authorization\":\"Bearer sk-live\"}}]}",
            "{\"providers\":[{\"name\":\"x\",\"type\":\"openai\",\"oauth\":{\"clientSecret\":\"plain\"}}]}",
            "{\"providers\":[{\"name\":\"x\",\"type\":\"nope\"}]}",
            "{\"providers\":[{\"name\":\"bad name!\",\"type\":\"ollama\"}]}",
            "{\"providers\":[{\"name\":\"x\",\"type\":\"ollama\"},{\"name\":\"x\",\"type\":\"ollama\"}],\"defaultProvider\":\"x\"}",
            "{\"providers\":[{\"name\":\"x\",\"type\":\"ollama\",\"temperature\":9}]}"
    })
    void providersRejectLiteralSecretsAndBrokenEntries(String body) throws Exception {
        assertThrows(SetupException.class, () -> new ProviderGroup().put(drafts, json(body)));
        assertFalse(drafts.sections().containsKey("providers"));
    }

    @Test
    void secretsAreMaskedWhenShown() throws Exception {
        drafts.save(java.util.Map.of("providers", json("[{\"name\":\"x\",\"type\":\"openai\","
                + "\"headers\":{\"Authorization\":\"Bearer sk-live\",\"X-Team\":\"blue\"}}]")));

        JsonNode shown = new ProviderGroup().get(drafts).get("providers").get(0);

        assertEquals("***", shown.get("headers").get("Authorization").asText());
        assertEquals("blue", shown.get("headers").get("X-Team").asText());
    }

    @Test
    void mcpAndRestEntriesRoundTrip() throws Exception {
        IntegrationGroup group = new IntegrationGroup();
        group.put(drafts, json("{"
                + "\"mcpServers\":[{\"name\":\"docs\",\"url\":\"https://mcp.example.com/mcp\","
                + "\"headers\":{\"Authorization\":\"Bearer ${DOCS_TOKEN}\"}}],"
                + "\"restApis\":[{\"name\":\"orders\",\"openApiUrl\":\"https://api.example.com/openapi.json\"}]}"));

        JsonNode reopened = group.get(drafts);

        assertEquals("docs", reopened.get("mcpServers").get(0).get("name").asText());
        assertEquals("Bearer ${DOCS_TOKEN}", reopened.get("mcpServers").get(0).get("headers").get("Authorization").asText());
        assertEquals("orders", reopened.get("restApis").get(0).get("name").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"mcpServers\":[{\"name\":\"a\",\"url\":\"https://x.example/mcp\",\"command\":\"node\"}]}",
            "{\"mcpServers\":[{\"name\":\"a\"}]}",
            "{\"mcpServers\":[{\"name\":\"a\",\"url\":\"https://x.example/mcp\",\"headers\":{\"Authorization\":\"Bearer abc\"}}]}",
            "{\"mcpServers\":[{\"name\":\"a\",\"url\":\"ftp://x.example/mcp\"}]}",
            "{\"mcpServers\":[{\"name\":\"a\",\"url\":\"https://x.example/mcp\"},{\"name\":\"a\",\"url\":\"https://y.example/mcp\"}]}",
            "{\"restApis\":[{\"name\":\"a\"}]}",
            "{\"restApis\":[{\"name\":\"a\",\"openApiUrl\":\"https://x.example/o.json\",\"openApiFile\":\"/tmp/o.json\"}]}"
    })
    void integrationsRejectBrokenEntries(String body) throws Exception {
        assertThrows(SetupException.class, () -> new IntegrationGroup().put(drafts, json(body)));
        assertFalse(drafts.sections().containsKey("mcpServers"));
        assertFalse(drafts.sections().containsKey("restApis"));
    }

    @Test
    void commandLineMcpServerOnlyWithTheCommandLineInterface() throws Exception {
        String stdio = "{\"mcpServers\":[{\"name\":\"local\",\"command\":\"node\"}]}";

        assertThrows(SetupException.class, () -> new IntegrationGroup().put(drafts, json(stdio)));

        new StartGroup().put(drafts, json("{\"ui\":\"cli\",\"store\":{\"kind\":\"directory\",\"directory\":\""
                + esc(dir.resolve("out")) + "\"},\"level\":\"standard\"}"));
        new IntegrationGroup().put(drafts, json(stdio));

        assertEquals("node", drafts.sections().get("mcpServers").get(0).get("command").asText());
        assertTrue(new IntegrationGroup().get(drafts).get("commandLineMcp").asBoolean());
    }

    @Test
    void loadedCommandLineServersAreHiddenAndKeptInWebMode() throws Exception {
        drafts.save(java.util.Map.of("mcpServers", json("[{\"name\":\"local\",\"command\":\"node\"},"
                + "{\"name\":\"docs\",\"url\":\"https://mcp.example.com/mcp\"}]")));

        JsonNode shown = new IntegrationGroup().get(drafts);
        assertEquals("local", shown.get("keptForCli").get(0).asText());
        assertEquals(1, shown.get("mcpServers").size());

        new IntegrationGroup().put(drafts, json("{\"mcpServers\":[{\"name\":\"docs\","
                + "\"url\":\"https://mcp.example.com/mcp\"}]}"));

        assertEquals(2, drafts.sections().get("mcpServers").size());
        assertEquals(1, new IntegrationGroup().get(drafts).get("mcpServers").size());
    }

    @Test
    void switchingToWebKeepsCommandLineServersForTheCommandLine() throws Exception {
        drafts.saveChoices(new org.kendar.llm.setup.draft.WizardChoices("cli", null, "standard", null, null, null, null, null));
        drafts.save(java.util.Map.of("mcpServers", json("[{\"name\":\"local\",\"command\":\"node\"}]")));

        new StartGroup().put(drafts, json("{\"ui\":\"web\",\"store\":{\"kind\":\"sql\"},"
                + "\"level\":\"standard\",\"authMode\":\"password\"}"));

        assertEquals("local", new StartGroup().get(drafts).get("commandMcpKept").get(0).asText());
        assertEquals(1, drafts.sections().get("mcpServers").size());
    }

    @Test
    void startChoicesAreSavedAndCleanupGoesToDockerSettings() throws Exception {
        StartGroup group = new StartGroup();
        group.put(drafts, json("{\"ui\":\"web\",\"store\":{\"kind\":\"directory\",\"directory\":\"" + esc(dir.resolve("out")) + "\"},"
                + "\"level\":\"hardened\",\"authMode\":\"both\","
                + "\"oidc\":{\"issuer\":\"https://login.example.com\",\"clientId\":\"jllm\",\"publicUrl\":\"https://jllm.example.com\"},"
                + "\"cleanup\":{\"idleMinutes\":30,\"retentionDays\":7,\"keepImages\":2}}"));

        JsonNode reopened = group.get(drafts);

        assertEquals("hardened", reopened.get("level").asText());
        assertEquals("both", reopened.get("authMode").asText());
        assertEquals("jllm", reopened.get("oidc").get("clientId").asText());
        assertEquals(30, reopened.get("cleanup").get("idleMinutes").asInt());
        assertEquals(30, drafts.sections().get("sandbox").get("docker").get("cleanup").get("idleMinutes").asInt());
        assertEquals(2, reopened.get("cleanup").get("keepImages").asInt());
        assertEquals(2, drafts.sections().get("sandbox").get("docker").get("cleanup").get("keepImages").asInt());
    }

    @Test
    void startSavesWorkspaceAndImageQuotasInMbAsBytes() throws Exception {
        StartGroup group = new StartGroup();
        group.put(drafts, json("{\"ui\":\"web\",\"store\":{\"kind\":\"directory\",\"directory\":\"" + esc(dir.resolve("out")) + "\"},"
                + "\"level\":\"standard\",\"authMode\":\"password\","
                + "\"cleanup\":{\"maxWorkspaceMb\":512,\"maxImageMb\":0}}"));

        JsonNode cleanup = drafts.sections().get("sandbox").get("docker").get("cleanup");
        assertEquals(512L * 1024 * 1024, cleanup.get("maxWorkspaceBytes").asLong());
        assertEquals(0L, cleanup.get("maxImageBytes").asLong());

        JsonNode reopened = group.get(drafts).get("cleanup");
        assertEquals(512, reopened.get("maxWorkspaceMb").asInt());
        assertEquals(0, reopened.get("maxImageMb").asInt());
    }

    @Test
    void startKeepsPluginFolderAndOtherCleanupKeys() throws Exception {
        drafts.saveChoices(new org.kendar.llm.setup.draft.WizardChoices("web", null, "standard", "password", null, "/plugins", null, null));
        drafts.save(java.util.Map.of("sandbox", json("{\"docker\":{\"cleanup\":{\"action\":\"stop\",\"idleMinutes\":5}}}")));

        new StartGroup().put(drafts, json("{\"ui\":\"cli\",\"store\":{\"kind\":\"directory\",\"directory\":\""
                + esc(dir.resolve("out")) + "\"},\"level\":\"quick\",\"cleanup\":{\"retentionDays\":3}}"));

        assertEquals("/plugins", drafts.choices().orElseThrow().pluginDir());
        JsonNode cleanup = drafts.sections().get("sandbox").get("docker").get("cleanup");
        assertEquals("stop", cleanup.get("action").asText());
        assertEquals(3, cleanup.get("retentionDays").asInt());
        assertFalse(cleanup.has("idleMinutes"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"ui\":\"web\",\"store\":{\"kind\":\"sql\"},\"level\":\"quick\",\"authMode\":\"oidc\"}",
            "{\"ui\":\"web\",\"store\":{\"kind\":\"sql\"},\"level\":\"loose\",\"authMode\":\"password\"}",
            "{\"ui\":\"web\",\"store\":{\"kind\":\"directory\"},\"level\":\"quick\",\"authMode\":\"password\"}",
            "{\"ui\":\"web\",\"store\":{\"kind\":\"sql\"},\"level\":\"quick\",\"authMode\":\"password\",\"cleanup\":{\"idleMinutes\":0}}",
            // the client id goes into the start command as it is
            "{\"ui\":\"web\",\"store\":{\"kind\":\"sql\"},\"level\":\"quick\",\"authMode\":\"oidc\",\"oidc\":{\"issuer\":"
                    + "\"https://idp.example.com\",\"clientId\":\"jllm\\\"&calc&\\\"\",\"publicUrl\":\"https://jllm.example.com\"}}",
            "{\"ui\":\"web\",\"store\":{\"kind\":\"sql\"},\"level\":\"quick\",\"authMode\":\"oidc\",\"oidc\":{\"issuer\":"
                    + "\"https://idp.example.com\",\"clientId\":\"$(calc)\",\"publicUrl\":\"https://jllm.example.com\"}}"
    })
    void startRejectsIncompleteChoices(String body) throws Exception {
        assertThrows(SetupException.class, () -> new StartGroup().put(drafts, json(body)));
        assertFalse(drafts.choices().isPresent());
    }

    @Test
    void pluginsAndSkillsRoundTrip() throws Exception {
        Path plugins = Files.createDirectories(dir.resolve("plugins"));
        Path skill = Files.writeString(dir.resolve("SKILL.md"), "# skill");
        PluginGroup group = new PluginGroup();
        group.put(drafts, json("{\"pluginDir\":\"" + esc(plugins) + "\",\"plugins\":{\"sample-tools\":{\"enabled\":true}},"
                + "\"skills\":[{\"name\":\"review\",\"description\":\"Reviews code\",\"path\":\"" + esc(skill) + "\"}]}"));

        JsonNode reopened = group.get(drafts);

        assertEquals(plugins.toAbsolutePath().normalize().toString(), reopened.get("pluginDir").asText());
        assertTrue(reopened.get("plugins").get("sample-tools").get("enabled").asBoolean());
        assertEquals("review", reopened.get("skills").get(0).get("name").asText());
    }

    @Test
    void savingThePluginPageKeepsTheSettingsOfEveryPlugin() throws Exception {
        Path skill = Files.writeString(dir.resolve("SKILL.md"), "# skill");
        drafts.save(java.util.Map.of("plugins", json("{\"js\":{\"enabled\":true,\"settings\":{\"strategy\":\"graal\"}},"
                + "\"elsewhere\":{\"enabled\":false,\"settings\":{\"deep\":{\"list\":[1,2]}},\"note\":\"mine\"}}")));
        JsonNode before = drafts.sections().get("plugins");
        PluginGroup group = new PluginGroup();

        // what the page sent back is what it got
        group.put(drafts, json("{\"plugins\":" + group.get(drafts).get("plugins") + ",\"skills\":[]}"));
        assertEquals(before, drafts.sections().get("plugins"));

        // a skill edit
        group.put(drafts, json("{\"plugins\":" + before + ",\"skills\":[{\"name\":\"review\",\"path\":\"" + esc(skill) + "\"}]}"));
        assertEquals(before, drafts.sections().get("plugins"));

        // a toggle, which names only the plugin it changes
        group.put(drafts, json("{\"plugins\":{\"js\":{\"enabled\":false}}}"));
        JsonNode after = drafts.sections().get("plugins");
        assertFalse(after.at("/js/enabled").asBoolean());
        assertEquals("graal", after.at("/js/settings/strategy").asText());
        assertEquals(before.get("elsewhere"), after.get("elsewhere"));
    }

    @Test
    void pluginFolderMustExist() throws Exception {
        assertThrows(SetupException.class, () -> new PluginGroup().put(drafts,
                json("{\"pluginDir\":\"" + esc(dir.resolve("missing")) + "\"}")));
    }

    @Test
    void catalogSavesOneEntryAndReopensPrefilled() throws Exception {
        CatalogGroup group = new CatalogGroup();
        group.put(drafts, json("{\"images\":[{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\","
                + "\"digest\":\"sha256:" + "a".repeat(64) + "\",\"mode\":\"isolated\"}]}"));

        JsonNode reopened = group.get(drafts);

        assertTrue(reopened.get("web").asBoolean());
        assertEquals(1, reopened.get("images").size());
        assertEquals("tools", reopened.get("images").get(0).get("name").asText());
        assertEquals("isolated", reopened.get("images").get(0).get("mode").asText());
        assertTrue(drafts.sections().containsKey("web.sandboxImages"));
    }

    @Test
    void emptyCatalogLeavesNoSection() throws Exception {
        CatalogGroup group = new CatalogGroup();
        group.put(drafts, json("{\"images\":[{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\",\"mode\":\"exposed\"}]}"));

        group.put(drafts, json("{\"images\":[]}"));

        assertFalse(drafts.sections().containsKey("web.sandboxImages"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"images\":[{\"name\":\"tools\",\"image\":\"bad image\",\"mode\":\"isolated\"}]}",
            "{\"images\":[{\"name\":\"Tools!\",\"image\":\"ghcr.io/example/tools:1.4\",\"mode\":\"isolated\"}]}",
            "{\"images\":[{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\",\"mode\":\"open\"}]}",
            "{\"images\":[{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\",\"mode\":\"isolated\",\"command\":\"sh\"}]}",
            "{\"images\":[{\"name\":\"a\",\"image\":\"x/y:1\",\"mode\":\"isolated\"},{\"name\":\"a\",\"image\":\"x/z:1\",\"mode\":\"isolated\"}]}"
    })
    void catalogRejectsFreeTextAndInvalidEntries(String body) throws Exception {
        assertThrows(SetupException.class, () -> new CatalogGroup().put(drafts, json(body)));
    }

    @Test
    void catalogIsRefusedForTheCommandLineInterface() throws Exception {
        drafts.saveChoices(new WizardChoices("cli", null, "standard", null, null, null, null, null));

        assertFalse(new CatalogGroup().get(drafts).get("web").asBoolean());
        assertThrows(SetupException.class, () -> new CatalogGroup().put(drafts,
                json("{\"images\":[{\"name\":\"tools\",\"image\":\"x/y:1\",\"mode\":\"isolated\"}]}")));
    }

    @Test
    void hardenedFillsTheGuideSettingsAndKeepsChosenValues() throws Exception {
        drafts.save(java.util.Map.of("sandbox", json("{\"docker\":{\"memory\":\"2g\"}}")));

        new StartGroup().put(drafts, json("{\"ui\":\"web\",\"store\":{\"kind\":\"sql\"},\"level\":\"hardened\","
                + "\"authMode\":\"password\"}"));

        JsonNode docker = drafts.sections().get("sandbox").get("docker");
        assertEquals("hardened", docker.get("profile").asText());
        assertEquals("none", docker.get("network").asText());
        assertEquals("2g", docker.get("memory").asText());
        assertEquals(30, docker.at("/cleanup/idleMinutes").asInt());
        assertTrue(drafts.sections().get("web").get("blockLocalHost").asBoolean());
        assertTrue(drafts.sections().get("permissions").get("deny").toString().contains("web_download"));
    }

    @Test
    void commandLineOffersNoHardenedLevelNorSql() {
        String folder = esc(dir.resolve("out"));
        assertThrows(SetupException.class, () -> new StartGroup().put(drafts, json("{\"ui\":\"cli\",\"store\":"
                + "{\"kind\":\"directory\",\"directory\":\"" + folder + "\"},\"level\":\"hardened\"}")));
        assertThrows(SetupException.class, () -> new StartGroup().put(drafts, json("{\"ui\":\"cli\",\"store\":"
                + "{\"kind\":\"sql\"},\"level\":\"standard\"}")));
    }

    @Test
    void startIsSavedOnlyAfterPut() throws Exception {
        assertFalse(new StartGroup().get(drafts).get("saved").asBoolean());
        new StartGroup().put(drafts, json("{\"ui\":\"web\",\"store\":{\"kind\":\"directory\",\"directory\":\""
                + esc(dir.resolve("out")) + "\"},\"level\":\"standard\",\"authMode\":\"password\"}"));
        JsonNode state = new StartGroup().get(drafts);
        assertTrue(state.get("saved").asBoolean());
        assertEquals(dir.resolve("out").resolve("webauth").toAbsolutePath().normalize().toString(), state.get("targetPath").asText());
    }

    @Test
    void importedLiteralSecretStaysEditable() throws Exception {
        drafts.save(java.util.Map.of("providers", json("[{\"name\":\"p\",\"type\":\"openai\",\"apiKey\":\"sk-literal\","
                + "\"headers\":{\"Authorization\":\"Bearer literal\"}}]"), "defaultProvider", json("\"p\"")));
        ProviderGroup group = new ProviderGroup();
        JsonNode shown = group.get(drafts).get("providers");
        assertEquals(Secrets.MASK, shown.get(0).get("apiKey").asText());

        ObjectMapper m = new ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode body = m.createObjectNode();
        com.fasterxml.jackson.databind.node.ArrayNode list = body.putArray("providers");
        list.add(shown.get(0));
        list.add(json("{\"name\":\"q\",\"type\":\"ollama\"}"));
        body.put("defaultProvider", "q");
        group.put(drafts, body);

        JsonNode stored = drafts.sections().get("providers").get(0);
        assertEquals("sk-literal", stored.get("apiKey").asText());
        assertEquals("Bearer literal", stored.at("/headers/Authorization").asText());
        assertThrows(SetupException.class, () -> group.put(drafts, json("{\"providers\":[{\"name\":\"r\",\"type\":\"openai\","
                + "\"apiKey\":\"sk-new\"}]}")));
    }

    @Test
    void skillPathMustBeAFile() throws Exception {
        assertThrows(SetupException.class, () -> new PluginGroup().put(drafts, json("{\"skills\":[{\"name\":\"review\","
                + "\"path\":\"" + esc(dir) + "\"}]}")));
    }
}
