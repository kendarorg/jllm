package org.kendar.llm.testui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.plugin.JllmPlugin;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.SettingField.Level;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The settings of a plugin as an administrator edits them in the web UI, drawn from its {@code describe()} and saved
 * through the settings API of the server, which asks its {@code validateSettings}. A value given to {@link #change} and
 * {@link #refuses} is the one to send: text, a number, a boolean, a list or a map of texts.
 */
public final class UiPluginForm implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Level level;
    private final List<SettingField> fields;
    private final String formId;
    private final UiPluginServer server;
    private final UiPage page;
    private boolean restart;

    private UiPluginForm(JllmPlugin plugin, Level level) {
        this.level = level;
        fields = plugin.describe().fields().stream().filter(f -> f.levels().contains(level)).toList();
        server = new UiPluginServer(plugin);
        if (level == Level.GLOBAL) {
            formId = "plugin-global-" + plugin.id();
            page = UiPage.component(server, "PluginsPanel", "{}");
            page.click("Settings");
        } else {
            formId = "plugin-ROLE-" + plugin.id() + "-field";
            page = UiPage.component(server, "PluginLevelPanel",
                    "{base: '" + UiPluginServer.ROLE_PLUGINS + "', level: 'ROLE', empty: 'No settings.'}");
        }
    }

    /** Administration > Plugins: the values for everybody. */
    public static UiPluginForm global(JllmPlugin plugin) {
        return new UiPluginForm(plugin, Level.GLOBAL);
    }

    /** The plugins of a role: the fields a role can set. */
    public static UiPluginForm role(JllmPlugin plugin) {
        return new UiPluginForm(plugin, Level.ROLE);
    }

    /** Every declared field of the level, and no other, has its label, its help, an input and the value in force. */
    public void showsEveryField() {
        assertFalse(fields.isEmpty(), "the plugin declares no field of the level " + level);
        assertEquals(fields.size(), page.count(".plugin-field"), "fields shown");
        for (SettingField f : fields) {
            assertEquals(f.label(), page.text("#" + id(f) + "-label"), f.key());
            if (f.help() != null) assertTrue(page.text("#" + id(f) + "-help").contains(f.help()), "the help of " + f.key());
            assertEquals(f.restart() ? 1 : 0, page.count(group(f) + " .badge"), "marked as needing a restart: " + f.key());
            assertShown(f, answered(f).path("effective"));
        }
    }

    /** Edits the field and saves: only that value is sent, the server takes it, and the form shows it as set here. */
    public void change(String key, Object value) {
        SettingField f = field(key);
        edit(f, value);
        save(f, JSON.valueToTree(value));
        assertShown(f, JSON.valueToTree(value));
        assertEquals("Set here", page.text("#" + id(f) + "-from"));
        restart |= f.restart();
        if (level == Level.GLOBAL) assertEquals(restart ? 1 : 0, page.count(".plugin-restart"), "asked for a restart");
    }

    /** Gives the field back to the value below, and saves. */
    public void reset(String key) {
        SettingField f = field(key);
        page.click("Reset: " + f.label());
        save(f, JSON.nullNode());
        assertFalse(answered(f).has("value"));
        assertShown(f, answered(f).path("effective"));
    }

    /** Edits the field and saves: the message is shown, nothing is stored, and the edit is discarded. */
    public void refuses(String key, Object value, String message) {
        SettingField f = field(key);
        JsonNode before = server.plugin(level);
        edit(f, value);
        page.click("Save");
        String shown = page.text(".plugin-form [role=alert]");
        assertTrue(shown.contains(message), "expected '" + message + "' in '" + shown + "'");
        assertEquals(before, server.plugin(level), "nothing is stored");
        page.click("Discard");
    }

    /** For what the methods above do not cover. */
    public UiPage page() {
        return page;
    }

    private void save(SettingField f, JsonNode value) {
        int before = server.sent(level).size();
        page.click("Save");
        assertEquals("", page.text(".plugin-form [role=alert]"), "refused: " + f.key());
        assertEquals("Saved.", page.text(".plugin-form [role=status]"));
        JsonNode sent = server.sent(level);
        assertEquals(before + 1, sent.size(), "requests");
        assertEquals(JSON.createObjectNode().set("settings", JSON.createObjectNode().set(f.key(), value)).toString(),
                sent.get(before).toString());
        assertTrue(page.disabled("Save"), "nothing left to save");
    }

    private void edit(SettingField f, Object value) {
        String input = "#" + id(f);
        switch (f.type()) {
            case BOOL -> {
                if (page.checkedAt(input) != (Boolean) value) page.clickAt(input);
            }
            case ENUM -> page.select(input, (String) value);
            case STRING_LIST -> page.type(input, String.join("\n", texts(value)));
            case STRING_MAP -> {
                String table = group(f) + " .kv ";
                while (page.count(table + "tbody tr") > 0) page.clickAt(table + "tbody tr:first-child button");
                int row = 0;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                    page.clickAt(table + "> button");
                    page.type(table + "[aria-label='Name " + ++row + "']", (String) e.getKey());
                    page.type(table + "[aria-label='Value of " + e.getKey() + "']", (String) e.getValue());
                }
            }
            default -> page.type(input, String.valueOf(value));
        }
    }

    private static List<String> texts(Object list) {
        return ((List<?>) list).stream().map(String.class::cast).toList();
    }

    private void assertShown(SettingField f, JsonNode value) {
        String input = "#" + id(f);
        switch (f.type()) {
            case BOOL -> assertEquals(value.asBoolean(), page.checkedAt(input), f.key());
            case STRING_LIST -> {
                List<String> lines = new ArrayList<>();
                value.forEach(v -> lines.add(v.asText()));
                assertEquals(String.join("\n", lines), page.value(input), f.key());
            }
            case STRING_MAP -> {
                assertEquals(value.size(), page.count(group(f) + " tbody tr"), f.key());
                value.properties().forEach(e -> assertEquals(e.getValue().asText(),
                        page.value(group(f) + " [aria-label='Value of " + e.getKey() + "']"), f.key()));
            }
            default -> assertEquals(value.asText(), page.value(input), f.key());
        }
    }

    /** The field in the answer of the server. */
    private JsonNode answered(SettingField field) {
        for (JsonNode f : server.plugin(level).path("fields")) if (f.path("key").asText().equals(field.key())) return f;
        return fail("the server does not answer " + field.key());
    }

    private SettingField field(String key) {
        return fields.stream().filter(f -> f.key().equals(key)).findFirst().orElseThrow(() -> new AssertionError("no field " + key));
    }

    private String id(SettingField f) {
        return formId + "-" + f.key();
    }

    private String group(SettingField f) {
        return ".plugin-field[aria-labelledby='" + id(f) + "-label']";
    }

    /** Fails when a script of the page logged an error. */
    @Override
    public void close() {
        page.close();
    }
}
