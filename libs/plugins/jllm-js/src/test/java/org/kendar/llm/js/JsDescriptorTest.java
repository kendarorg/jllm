package org.kendar.llm.js;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginMerge;
import org.kendar.llm.harness.plugin.SettingField;
import org.kendar.llm.harness.plugin.SettingField.Level;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** What the js plugin says about its settings, on a plugin that is not installed. */
class JsDescriptorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JsPlugin plugin = new JsPlugin();
    private final PluginDescriptor descriptor = plugin.describe();

    @Test
    void everySettingIsDeclaredWithTheDefaultOfTheCode() {
        assertEquals(Arrays.stream(JsSettings.class.getRecordComponents()).map(RecordComponent::getName)
                .collect(Collectors.toSet()), descriptor.fields().stream().map(SettingField::key).collect(Collectors.toSet()));
        for (SettingField f : descriptor.fields()) assertNotNull(f.defaultValue(), f.key());
        assertEquals(JsSettings.defaults(), JsSettings.from(PluginMerge.merge(descriptor, null, List.of())));
    }

    @Test
    void onlyTheStrategyIsSetPerRoleAndNothingPerUser() {
        for (SettingField f : descriptor.fields()) {
            assertEquals(f.key().equals("strategy") ? Set.of(Level.GLOBAL, Level.ROLE) : Set.of(Level.GLOBAL), f.levels(),
                    f.key());
        }
    }

    @Test
    void theFieldsThatConfigureAnEngineNeedARestart() {
        assertEquals(Set.of("engine", "policy", "inProcessAllowed", "maxConcurrentRuns", "maxHeapMemory",
                        "maxIsolateMemory", "maxAstDepth", "heapKillRatio"),
                descriptor.fields().stream().filter(SettingField::restart).map(SettingField::key).collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"strategy|\"Bad Id\"", "heapKillRatio|0", "engine|\"turbo\"",
            "maxWallSeconds|0", "maxHeapMemory|\"lots\""})
    void aValueTheParserRefusesIsRefused(String key, String value) throws Exception {
        ObjectNode merged = PluginMerge.merge(descriptor, null, List.of());
        plugin.validateSettings(merged);
        merged.set(key, MAPPER.readTree(value));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> plugin.validateSettings(merged));

        assertTrue(e.getMessage().contains(key), e.getMessage());
    }
}
