package org.kendar.llm.harness.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.sandbox.SandboxKind;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The settings map of a role: caps, keys, unknown features and the derived sandbox. */
class RoleSettingsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Role role(Map<String, JsonNode> settings) {
        return new Role("dev", List.of("*"), false, "ask", false, Map.of(), settings);
    }

    @Test
    void unknownKeysAreKeptAsTheyAre() throws Exception {
        JsonNode idp = MAPPER.readTree("{\"groups\":[\"a\",\"b\"],\"nested\":{\"x\":1}}");
        Map<String, JsonNode> in = new LinkedHashMap<>();
        in.put("idp", idp);
        in.put("x_feature-2", TextNode.valueOf("v"));
        Role r = role(in);
        assertEquals(in, r.settings());
        assertEquals(idp, r.setting("idp"));
        assertNull(r.setting("missing"));
        assertEquals(SandboxKind.NONE, r.sandbox().kind());
    }

    @Test
    void settingsAreCopies() throws Exception {
        ObjectNode idp = (ObjectNode) MAPPER.readTree("{\"a\":1}");
        Role r = role(Map.of("idp", idp));
        idp.put("a", 2);
        assertEquals(1, r.setting("idp").path("a").asInt());
        ((ObjectNode) r.setting("idp")).put("a", 3);
        assertEquals(1, r.setting("idp").path("a").asInt());
        assertThrows(UnsupportedOperationException.class, () -> r.settings().put("b", TextNode.valueOf("x")));
    }

    @Test
    void nullValuesAreDropped() {
        Map<String, JsonNode> in = new LinkedHashMap<>();
        in.put("a", null);
        in.put("b", JsonNodeFactory.instance.nullNode());
        assertTrue(role(in).settings().isEmpty());
        assertTrue(role(null).settings().isEmpty());
    }

    @Test
    void invalidAndReservedKeysAreRejected() {
        for (String k : List.of("", "Upper", "has space", "dot.ted", "x".repeat(65), "name", "tools", "readonly",
                "approval", "toolpermissions", "settings")) {
            Map<String, JsonNode> in = new LinkedHashMap<>();
            in.put(k, TextNode.valueOf("v"));
            assertThrows(IllegalArgumentException.class, () -> role(in), k);
            assertFalse(Role.settingKey(k), k);
        }
        Map<String, JsonNode> nullKey = new LinkedHashMap<>();
        nullKey.put(null, TextNode.valueOf("v"));
        assertThrows(IllegalArgumentException.class, () -> role(nullKey));
        assertTrue(Role.settingKey("x".repeat(64)));
        assertTrue(Role.settingKey(Role.SANDBOX));
    }

    @Test
    void depthIsCapped() {
        assertDoesNotThrow(() -> role(Map.of("deep", nested(Role.MAX_SETTINGS_DEPTH))));
        assertThrows(IllegalArgumentException.class, () -> role(Map.of("deep", nested(Role.MAX_SETTINGS_DEPTH + 1))));
    }

    /** A value {@code levels} deep: a scalar is level 1, each object around it one more. */
    private static JsonNode nested(int levels) {
        JsonNode n = TextNode.valueOf("leaf");
        for (int i = 1; i < levels; i++) {
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            o.set("k", n);
            n = o;
        }
        return n;
    }

    @Test
    void sizeIsCapped() {
        String big = "x".repeat(Role.MAX_SETTINGS_BYTES);
        assertThrows(IllegalArgumentException.class, () -> role(Map.of("big", TextNode.valueOf(big))));
        // the cap is on the whole map, not per key
        String half = "x".repeat(Role.MAX_SETTINGS_BYTES / 2);
        assertThrows(IllegalArgumentException.class,
                () -> role(Map.of("a", TextNode.valueOf(half), "b", TextNode.valueOf(half))));
        assertDoesNotThrow(() -> role(Map.of("ok", TextNode.valueOf("x".repeat(Role.MAX_SETTINGS_BYTES - 100)))));
    }

    @Test
    void withSettingReplacesAndRemoves() {
        Role r = role(Map.of("idp", TextNode.valueOf("a")));
        Role sb = r.withSetting(Role.SANDBOX, RoleSandbox.of("docker-isolated", "user", "none", false, null, null).toJson());
        assertEquals(List.of("idp", "sandbox"), List.copyOf(sb.settings().keySet()));
        assertEquals(SandboxKind.DOCKER_ISOLATED, sb.sandbox().kind());
        assertEquals("user", sb.sandbox().scope());
        assertEquals("none", sb.sandbox().network());
        assertEquals(List.of("idp"), List.copyOf(r.settings().keySet()), "the original is unchanged");
        Role replaced = sb.withSetting("idp", TextNode.valueOf("b"));
        assertEquals("b", replaced.setting("idp").asText());
        Role removed = replaced.withSetting("idp", null);
        assertEquals(List.of("sandbox"), List.copyOf(removed.settings().keySet()));
        assertEquals(removed.settings(), removed.withSetting("missing", null).settings());
        assertThrows(IllegalArgumentException.class, () -> r.withSetting("Bad", TextNode.valueOf("x")));
        assertEquals(r.name(), removed.name());
        assertEquals(r.tools(), removed.tools());
    }

    @Test
    void sandboxIsLenientOnBadValues() throws Exception {
        for (String bad : List.of("\"local\"", "{\"kind\":\"local\"}", "[1]", "{\"kind\":\"spaceship\"}",
                "{\"kind\":\"docker-open\",\"scope\":\"planet\"}",
                "{\"kind\":\"docker-isolated\",\"network\":\"host\"}",
                "{\"kind\":\"docker-open\",\"localFallback\":\"yes\"}")) {
            Role r = role(Map.of(Role.SANDBOX, MAPPER.readTree(bad)));
            assertEquals(RoleSandbox.NONE, r.sandbox(), bad);
            assertEquals(MAPPER.readTree(bad), r.setting(Role.SANDBOX), "the stored value is kept: " + bad);
            assertThrows(IllegalArgumentException.class, () -> RoleSandbox.parse(MAPPER.readTree(bad)), bad);
        }
    }

    @Test
    void sharedLocalNetworkAndFallbackFields() throws Exception {
        assertFalse(RoleSandbox.of("shared-local", null, null, false, null, null).networkGranted());
        assertTrue(RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"shared-local\",\"network\":true}")).networkGranted());
        assertTrue(RoleSandbox.of("shared-local", null, "default", false, null, null).networkGranted());
        assertFalse(RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"shared-local\",\"network\":false}")).networkGranted());
        assertFalse(RoleSandbox.of("docker-open", null, "default", false, null, null).networkGranted());

        RoleSandbox fb = RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-isolated\",\"localFallback\":true}"));
        assertTrue(fb.localFallback());
        assertEquals(fb, RoleSandbox.parse(fb.toJson()));
        assertFalse(RoleSandbox.of("docker-open", null, null, false, null, null).localFallback(), "off by default");
        assertFalse(RoleSandbox.of("shared-local", null, null, true, null, null).localFallback(), "only docker kinds fall back");
    }

    @Test
    void sandboxJsonRoundTrip() {
        for (RoleSandbox sb : List.of(RoleSandbox.NONE, RoleSandbox.of("shared-local", null, null, false, null, null),
                RoleSandbox.of("docker-open", "chat", null, false, null, null), RoleSandbox.of("docker-isolated", "user", "default", false, null, null))) {
            assertEquals(sb, RoleSandbox.parse(sb.toJson()));
            assertEquals(sb, role(Map.of(Role.SANDBOX, sb.toJson())).sandbox());
        }
        assertEquals(RoleSandbox.NONE, RoleSandbox.parse(null));
        assertFalse(RoleSandbox.of("docker-open", "chat", null, false, null, null).toJson().has("network"));
    }

    @Test
    void adminKeepsEveryToolAndItsSettings() {
        Role a = Role.admin("off", Map.of(), Map.of("idp", TextNode.valueOf("x")));
        assertTrue(a.fixed());
        assertEquals(List.of("*"), a.tools());
        assertEquals("x", a.setting("idp").asText());
        assertTrue(Role.ADMIN.settings().isEmpty());
    }

    @Test
    void sandboxLimitsAndCleanupAreValidatedNormalizedAndRoundTrip() throws Exception {
        JsonNode in = MAPPER.readTree("{\"kind\":\"docker-isolated\",\"limits\":{\"memory\":\"2G\",\"cpus\":\"1.5\",\"pidsLimit\":64},"
                + "\"cleanup\":{\"idleMinutes\":30,\"action\":\"backup+remove\",\"retentionDays\":7,"
                + "\"maxWorkspaceBytes\":1048576,\"maxImageBytes\":2097152,\"keepImages\":2}}");
        RoleSandbox sb = RoleSandbox.parse(in);
        assertEquals("2G", sb.limits().memory());
        assertEquals("backup-remove", sb.cleanup().action(), "backup+remove is read as backup-remove");
        assertEquals(sb, RoleSandbox.parse(sb.toJson()));
        var merged = sb.cleanup().over(org.kendar.llm.harness.HarnessConfig.Cleanup.defaults());
        assertEquals(30, merged.idleMinutes());
        assertEquals(2097152, merged.maxImageBytes());
        assertEquals(2, merged.keepImages());
        // unset fields keep the configured default
        var partial = RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-open\",\"cleanup\":{\"idleMinutes\":5}}"));
        assertEquals(org.kendar.llm.harness.HarnessConfig.Cleanup.DEFAULT_MAX_IMAGE_BYTES,
                partial.cleanup().over(org.kendar.llm.harness.HarnessConfig.Cleanup.defaults()).maxImageBytes());
        // only docker kinds carry them
        assertNull(RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"shared-local\",\"limits\":{\"memory\":\"1g\"}}")).limits());
        for (String bad : List.of("{\"memory\":\"lots\"}", "{\"memory\":\"0m\"}", "{\"cpus\":\"-1\"}", "{\"cpus\":\"fast\"}",
                "{\"pidsLimit\":2}", "{\"pidsLimit\":\"x\"}", "{\"swap\":\"1g\"}")) {
            assertThrows(IllegalArgumentException.class,
                    () -> RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-open\",\"limits\":" + bad + "}")), bad);
        }
        for (String bad : List.of("{\"action\":\"explode\"}", "{\"idleMinutes\":-1}", "{\"retentionDays\":-1}",
                "{\"maxWorkspaceBytes\":-5}", "{\"maxImageBytes\":-5}", "{\"maxImageBytes\":1.5}", "{\"idleMinutes\":\"soon\"}", "{\"keepImages\":-1}", "{\"keepImages\":101}",
                "{\"keep\":1}")) {
            assertThrows(IllegalArgumentException.class,
                    () -> RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-open\",\"cleanup\":" + bad + "}")), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-open\",\"limits\":[1]}")));
    }

    @Test
    void scopesAndTheDownloadPermissionAreValidatedNormalizedAndDockerOnly() throws Exception {
        RoleSandbox two = RoleSandbox.parse(MAPPER.readTree(
                "{\"kind\":\"docker-open\",\"scopes\":[\"chat\",\"user\",\"chat\"],\"downloadBackups\":true}"));
        assertEquals(List.of("chat", "user"), two.scopes());
        assertEquals("chat", two.scope(), "the default is chat when listed");
        assertTrue(two.userChooses() && two.downloadBackups());
        assertEquals("user", two.forUserChoice("user").scope());
        assertEquals("chat", two.forUserChoice("cloud").scope(), "an unknown pick is ignored");
        assertEquals(two, RoleSandbox.parse(two.toJson()), "round trip");

        RoleSandbox one = RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-open\",\"scopes\":[\"user\"]}"));
        assertEquals("user", one.scope());
        assertFalse(one.userChooses());
        assertEquals(List.of("user"), one.forUserChoice("chat").allowedScopes() , "a pick outside the allowed one is ignored");
        assertEquals("user", one.forUserChoice("chat").scope());
        assertEquals(List.of(), RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-open\"}")).allowedScopes());

        RoleSandbox local = RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"shared-local\",\"scopes\":[\"chat\",\"user\"],\"downloadBackups\":true}"));
        assertTrue(local.scopes().isEmpty() && !local.downloadBackups(), "container fields only apply to docker kinds");
        for (String bad : List.of("\"scopes\":[\"cloud\"]", "\"scopes\":\"chat\"", "\"scopes\":[1]", "\"scopes\":[\"chat\",\"user\"],\"scope\":\"cloud\"",
                "\"downloadBackups\":\"yes\"")) {
            assertThrows(IllegalArgumentException.class,
                    () -> RoleSandbox.parse(MAPPER.readTree("{\"kind\":\"docker-open\"," + bad + "}")), bad);
        }
    }
}
