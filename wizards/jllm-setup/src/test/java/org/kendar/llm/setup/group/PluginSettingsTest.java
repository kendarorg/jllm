package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.api.SetupApi;
import org.kendar.llm.setup.apply.Applier;
import org.kendar.llm.setup.apply.DockerBundle;
import org.kendar.llm.setup.apply.Export;
import org.kendar.llm.setup.apply.Review;
import org.kendar.llm.setup.apply.RunCommand;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlSettingsSink;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginSettingsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ISSUER = "'mailIssuer':'https://idp.example.com'";

    @TempDir
    Path dir;
    private DraftService drafts;
    private final PluginGroup group = new PluginGroup();

    @BeforeEach
    void startDraft() {
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")),
                dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, null, false));
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text.replace('\'', '"'));
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private void put(Path plugins, String entries) {
        ObjectNode body = MAPPER.createObjectNode().put("pluginDir", plugins.toString());
        body.set("plugins", json(entries));
        group.put(drafts, body);
    }

    private String refused(Path plugins, String entries) {
        Map<String, JsonNode> before = drafts.sections();
        String message = assertThrows(SetupException.class, () -> put(plugins, entries)).getMessage();
        assertEquals(before, drafts.sections(), "nothing is stored");
        return message;
    }

    private JsonNode settings() {
        return drafts.sections().get("plugins").at("/mailer/settings");
    }

    // ---- scan

    @Test
    void theScanJoinsTheHarnessAndTheWebPluginAndDescribesThem() throws Exception {
        String body = MAPPER.createObjectNode().put("directory", PluginJars.mailer().toString()).toString();
        SetupApi.Response response = new SetupApi(drafts).handle("POST", "/api/plugins/scan", body);

        assertEquals(200, response.status(), response.body());
        JsonNode scan = MAPPER.readTree(response.body());
        assertEquals(0, scan.get("warnings").size(), scan.toString());
        assertEquals(1, scan.get("plugins").size());
        JsonNode plugin = scan.get("plugins").get(0);
        assertEquals("mailer", plugin.get("id").asText());
        assertEquals("mailer-1.0.jar", plugin.get("jar").asText());
        assertEquals("Sends mail", plugin.get("description").asText());
        Map<String, JsonNode> fields = new LinkedHashMap<>();
        plugin.get("fields").forEach(f -> fields.put(f.get("key").asText(), f));
        assertTrue(fields.keySet().containsAll(List.of("limit", "color", "hosts", "theme", "mailIssuer", "mailClientSecret")));
        assertEquals(json("{'key':'limit','type':'INT','label':'Limit','help':'Mails per call','default':5,'options':[],"
                + "'min':1.0,'max':10.0,'levels':['GLOBAL'],'restart':false}"), MAPPER.readTree(fields.get("limit").toString()));
        assertEquals(json("['ROLE','USER']"), fields.get("color").get("levels"));
        assertEquals(json("['dark','light']"), fields.get("theme").get("options"));
        assertTrue(fields.get("theme").get("restart").asBoolean());
        assertEquals(json("[{'name':'mail','label':'Mail','kind':'OAUTH','perUser':true},"
                + "{'name':'files','label':'Files','kind':'TOKEN','perUser':false}]"), plugin.get("connections"));
    }

    @Test
    void aPluginThatCannotDescribeItselfIsAWarningAndAnIgnoredJarIsNotRead() throws Exception {
        Path plugins = PluginJars.folder();
        PluginJars.write(plugins, "a-1.0.jar", PluginJars.HARNESS, "aaa", "throw new UnsupportedOperationException(\"no idea\");", "");
        PluginJars.write(plugins, "b-1.0.jar", PluginJars.HARNESS, "bbb", "return PluginDescriptor.of(\"Works\");", "");
        PluginJars.write(plugins, "c-1.0.jar", PluginJars.WEB, "ccc", "return PluginDescriptor.of(\"Hidden\");",
                "  static { System.setProperty(\"setup.jarignore\", \"1\"); }");
        Files.writeString(plugins.resolve(".jarignore"), "c\n");

        JsonNode scan = group.scan(plugins.toString());

        assertEquals(1, scan.get("plugins").size());
        assertEquals("bbb", scan.at("/plugins/0/id").asText());
        assertEquals(0, scan.at("/plugins/0/fields").size());
        assertTrue(scan.get("warnings").toString().contains("a-1.0.jar cannot describe itself: no idea"));
        assertTrue(scan.get("warnings").toString().contains("ignored by .jarignore"));
        assertNull(System.getProperty("setup.jarignore"));
    }

    @Test
    void aFolderIsNotReadByOnlySavingItsPath() throws Exception {
        Path plugins = PluginJars.folder();
        PluginJars.write(plugins, "quiet-1.0.jar", PluginJars.HARNESS, "quiet", "return PluginDescriptor.of(\"Quiet\");",
                "  static { System.setProperty(\"setup.quiet\", \"1\"); }");
        put(plugins, "{}");
        assertNull(System.getProperty("setup.quiet"));
    }

    // ---- save

    @Test
    void valuesAreMergedResetAndKeptWithoutAField() throws Exception {
        Path plugins = PluginJars.mailer();
        drafts.save(Map.of("plugins", json("{'mailer':{'enabled':true,'settings':{'custom':{'a':1},'limit':3}}}")));

        put(plugins, "{'mailer':{'enabled':true,'settings':{'hosts':['a','b'],'last':9}}}");
        assertEquals(json("{'custom':{'a':1},'limit':3,'hosts':['a','b'],'last':9}"), settings());

        put(plugins, "{'mailer':{'enabled':true,'settings':{'limit':null,'last':null,'hosts':null,'theme':''}}}");
        assertEquals(json("{'custom':{'a':1}}"), settings());

        put(plugins, "{'mailer':{'enabled':false,'settings':{'custom':null}}}");
        assertEquals(json("{'enabled':false}"), drafts.sections().get("plugins").get("mailer"));
    }

    @Test
    void aValueThePluginCannotRunWithIsRefused() throws Exception {
        Path plugins = PluginJars.mailer();
        assertTrue(refused(plugins, "{'mailer':{'enabled':true,'settings':{'limit':11}}}").contains("must be at most 10"));
        assertTrue(refused(plugins, "{'mailer':{'enabled':true,'settings':{'theme':'pink'}}}").contains("must be one of"));
        assertTrue(refused(plugins, "{'mailer':{'enabled':true,'settings':{'color':'red'}}}").contains("per role or by each user"));
        // against the default of limit, which is not given
        assertTrue(refused(plugins, "{'mailer':{'enabled':true,'settings':{'last':2}}}").contains("last is below limit"));
        String secret = refused(plugins, "{'mailer':{'enabled':true,'settings':{'mailClientSecret':'hunter2'}}}");
        assertTrue(secret.contains("env:NAME"));
        assertFalse(secret.contains("hunter2"));

        put(plugins, "{'mailer':{'enabled':true,'settings':{'mailClientSecret':'env:MAIL_SECRET'}}}");
        assertEquals("env:MAIL_SECRET", settings().get("mailClientSecret").asText());
    }

    @Test
    void anImportedWrongValueStopsOnlyItsOwnPluginAndIsReviewed() throws Exception {
        Path plugins = PluginJars.mailer();
        drafts.save(Map.of("plugins", json("{'mailer':{'enabled':false,'settings':{'limit':99}},'gone':{'enabled':true,'settings':{'x':1}}}")));

        put(plugins, "{'gone':{'enabled':true,'settings':{'x':2}},'mailer':{'enabled':false,'settings':{'limit':99}}}");
        assertEquals(2, drafts.sections().get("plugins").at("/gone/settings/x").asInt(), "not found: kept unchecked");
        assertTrue(refused(plugins, "{'mailer':{'enabled':true}}").contains("must be at most 10"));

        drafts.save(Map.of("plugins", json("{'mailer':{'enabled':true,'settings':{'limit':99}}}")));
        choose("web");
        assertTrue(warnings().contains("plugin-settings:mailer"));
        put(plugins, "{'mailer':{'enabled':false}}");
        assertFalse(warnings().contains("plugin-settings:mailer"));
    }

    @Test
    void anImportedPlainSecretIsShownMaskedAndComesBack() throws Exception {
        drafts.save(Map.of("plugins", json("{'other':{'enabled':true,'settings':{'apiKey':'hunter2','tokenRef':1,'clientSecret':'env:X'}}}")));
        JsonNode shown = group.get(drafts).get("plugins");
        assertFalse(shown.toString().contains("hunter2"));
        assertEquals("env:X", shown.at("/other/settings/clientSecret").asText());

        ObjectNode body = MAPPER.createObjectNode();
        body.set("plugins", shown);
        group.put(drafts, body);
        assertEquals("hunter2", drafts.sections().get("plugins").at("/other/settings/apiKey").asText());

        choose("web");
        assertEquals(List.of("literal-secret:plugins.other.settings.apiKey"),
                warnings().stream().filter(w -> w.startsWith("literal")).toList());
    }

    // ---- connections

    private void choose(String ui) {
        String pluginDir = drafts.choices().map(WizardChoices::pluginDir).orElse(null);
        drafts.saveChoices(new WizardChoices(ui, new WizardChoices.Store("directory", dir.resolve("out").toString(), null),
                "standard", "web".equals(ui) ? "password" : null, null, pluginDir, null, null));
    }

    private List<String> warnings() {
        return Review.warnings(drafts).stream().map(Review.Warning::id).toList();
    }

    private void admin() {
        new UserGroup().put(drafts, json("{'users':[{'id':'admin','name':'Admin','role':'admin','password':'a-long-password'}]}"));
    }

    @Test
    void aRedirectLoginNeedsThePublicUrlInTheWebInterfaceOnly() throws Exception {
        Path plugins = PluginJars.mailer();
        choose("web");
        put(plugins, "{'mailer':{'enabled':true}}"); // its login is not configured: jllm-web leaves it out
        assertFalse(warnings().contains("plugin-token-key"));

        assertTrue(refused(plugins, "{'mailer':{'enabled':true,'settings':{" + ISSUER + "}}}").contains("public URL"));
        put(plugins, "{'mailer':{'enabled':true,'settings':{" + ISSUER + ",'mailFlow':'device_code'}}}");
        assertTrue(warnings().contains("plugin-token-key"));
        assertTrue(refused(plugins, "{'mailer':{'enabled':true,'settings':{'mailFlow':null}}}").contains("public URL"));

        choose("cli");
        put(plugins, "{'mailer':{'enabled':true,'settings':{'mailFlow':null}}}");
        assertFalse(warnings().contains("plugin-token-key"));
    }

    @Test
    void applyIsRefusedWithoutThePublicUrlAndWritesTheSettingsWithIt() throws Exception {
        Path plugins = PluginJars.mailer();
        choose("web");
        admin();
        put(plugins, "{}");
        drafts.save(Map.of("plugins", json("{'mailer':{'enabled':true,'settings':{" + ISSUER + ",'limit':4,'mailClientSecret':'env:MAIL_SECRET'}}}")));
        JsonNode expected = drafts.sections().get("plugins");
        Applier.Request all = new Applier.Request(new ArrayList<>(warnings()), null, null, null);

        assertTrue(all.confirmed().contains("plugin-token-key"));
        assertTrue(Review.build(drafts, null).get("notes").toString().contains("public URL"));
        assertTrue(assertThrows(SetupException.class, () -> new Applier(drafts).apply(all)).getMessage().contains("public URL"));
        assertThrows(SetupException.class, () -> Export.bundle(drafts, "sqlite"));

        assertThrows(SetupException.class, () -> group.put(drafts, json("{'publicUrl':'jllm.example.com'}")));
        ObjectNode url = MAPPER.createObjectNode().put("pluginDir", plugins.toString()).put("publicUrl", "https://jllm.example.com");
        group.put(drafts, url);
        assertEquals("https://jllm.example.com", group.get(drafts).get("publicUrl").asText());

        new Applier(drafts).apply(all);
        assertEquals(expected, MAPPER.readTree(dir.resolve("out/webauth/stored-settings.json").toFile()).get("plugins"));

        String jdbc = "jdbc:sqlite:" + dir.resolve("store.db").toString().replace('\\', '/');
        drafts.saveChoices(drafts.choices().orElseThrow().withStore(new WizardChoices.Store("sql", null, null)));
        new Applier(drafts).apply(new Applier.Request(all.confirmed(), jdbc, null, null));
        try (Database db = Database.open(new SqlConfig(jdbc, null, null, 1, null))) {
            assertEquals(expected, new SqlSettingsSink(db).sections().get("plugins"));
        }

        JsonNode run = RunCommand.compose(drafts).at("/commands/0");
        assertTrue(run.get("command").asText().contains("--jllm.web.public-url=https://jllm.example.com"));
        assertTrue(run.get("notes").toString().contains("JLLM_TOKEN_KEY"));
        assertTrue(run.get("notes").toString().contains("MAIL_SECRET"));

        Map<String, String> zip = unzip(Export.bundle(drafts, "sqlite").content());
        assertTrue(zip.get("jllm-web-sqlite/jllm-sqlite.sql").contains("mailIssuer"));
        assertTrue(zip.get("jllm-web-sqlite/start-jllm-web.sh").contains("--jllm.web.public-url=https://jllm.example.com"));

        Path release = Files.createDirectories(dir.resolve("release"));
        Files.writeString(release.resolve("jllm-web.jar"), "web jar");
        Files.writeString(Files.createDirectories(release.resolve("lib-ext/sql")).resolve("jllm-sql-1.jar"), "sql");
        drafts.saveJars(release.resolve("jllm-web.jar").toString(), null);
        Map<String, String> docker = unzip(Files.readAllBytes(DockerBundle.write(drafts,
                new DockerBundle.Options("postgres", false, 1), Clock.systemUTC()).zip()));
        String env = docker.get("jllm-docker-postgres/.env");
        assertTrue(env.contains("JLLM_PUBLIC_URL='https://jllm.example.com'"), env);
        assertTrue(env.contains("JLLM_HOST='jllm.example.com'"), env);
        assertTrue(env.contains("\nMAIL_SECRET="), env);
        assertTrue(docker.get("jllm-docker-postgres/docker-compose.yml").contains("MAIL_SECRET: "));
        assertTrue(docker.get("jllm-docker-postgres/db/10-jllm.sql").contains("mailIssuer"));
    }

    @Test
    void theCommandLineSettingsHoldThePluginSettings() throws Exception {
        choose("cli");
        put(PluginJars.mailer(), "{'mailer':{'enabled':true,'settings':{'limit':4}}}");
        Map<String, String> zip = unzip(Export.bundle(drafts, null).content());
        assertEquals(4, MAPPER.readTree(zip.get("jllm-cli/settings.json")).at("/plugins/mailer/settings/limit").asInt());
    }

    private static Map<String, String> unzip(byte[] zip) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                out.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }
}
