package org.kendar.llm.testui;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.plugin.JllmPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.SettingField.Level;
import org.kendar.llm.harness.plugin.SettingField.Type;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The settings form with every type of field, and what the checks of {@link UiPluginForm} notice. */
class UiPluginFormTest {

    private static final class Probe implements JllmPlugin {
        @Override
        public String id() {
            return "probe";
        }

        @Override
        public PluginDescriptor describe() {
            return new PluginDescriptor("Has every type of field.", List.of(
                    SettingField.of("text", Type.STRING, "Text").withHelp("Any text").withDefault("hello")
                            .withLevels(Level.GLOBAL, Level.ROLE),
                    SettingField.of("count", Type.INT, "Count").withDefault(5).withRange(1, 100),
                    SettingField.of("ratio", Type.NUMBER, "Ratio").withDefault(0.5),
                    SettingField.of("on", Type.BOOL, "On").withDefault(true),
                    SettingField.oneOf("mode", "Mode", "slow", "fast").withDefault("slow").needsRestart(),
                    SettingField.of("size", Type.SIZE, "Size").withDefault("1MB"),
                    SettingField.of("tags", Type.STRING_LIST, "Tags").withDefault(List.of("a", "b")),
                    SettingField.of("names", Type.STRING_MAP, "Names").withDefault(Map.of("old", "1")),
                    SettingField.of("key", Type.SECRET_REF, "Key")), null, null);
        }

        @Override
        public void validateSettings(JsonNode settings) {
            if (settings.path("text").asText().equals("bad")) throw new IllegalArgumentException("No bad text");
        }
    }

    @Test
    void everyTypeIsShownChangedAndReset() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("text", "bye");
        values.put("count", 7);
        values.put("ratio", 0.25);
        values.put("on", false);
        values.put("size", "2MB");
        values.put("tags", List.of("x", "y", "z"));
        values.put("names", new LinkedHashMap<>(Map.of("one", "1")));
        values.put("key", "env:PROBE_API_KEY");
        values.put("mode", "fast");
        try (UiPluginForm form = UiPluginForm.global(new Probe())) {
            form.showsEveryField();
            values.forEach(form::change);
            form.showsEveryField();
            values.keySet().forEach(form::reset);
        }
    }

    @Test
    void theRefusalsAreShown() {
        try (UiPluginForm form = UiPluginForm.global(new Probe())) {
            form.refuses("count", "many", "Must be a whole number");
            form.refuses("count", 101, "must be at most 100");
            form.refuses("text", "bad", "No bad text");
            form.refuses("key", "secret", "env:NAME");
            form.change("text", "good");
        }
    }

    @Test
    void aRoleSetsItsFieldsOnly() {
        try (UiPluginForm form = UiPluginForm.role(new Probe())) {
            form.showsEveryField();
            assertEquals("Text", form.page().text(".plugin-field-name"));
            form.change("text", "for the role");
            form.reset("text");
            form.refuses("text", "bad", "No bad text");
        }
    }

    @Test
    void theScriptsOfTheUiAreFoundInTheSourceTree() {
        assertNull(UiRuntime.class.getResource("/static/main.js"), "not on the class path of this module");
        try (UiRuntime ui = new UiRuntime(new UiStub(), false)) {
            assertEquals("not set", ui.call("pluginFields.js", "m => m.show({type: 'STRING'}, null)").asString());
            AssertionError e = assertThrows(AssertionError.class, () -> ui.load("/static/nope.js"));
            assertTrue(e.getMessage().contains("jllm-web/src/main/resources"), e.getMessage());
        }
    }
}
