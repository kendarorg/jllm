package org.kendar.llm.harness.plugin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/** Puts the values of a plugin's settings together. A value replaces the one below it whole, lists and maps included. */
public final class PluginMerge {

    private PluginMerge() {
    }

    /**
     * The defaults of the fields, the global values, then each override. An override sets only the fields that declare
     * its level, whatever is stored; a global key without a field is kept.
     *
     * @param overrides the winner last
     */
    public static ObjectNode merge(PluginDescriptor descriptor, JsonNode global, List<PluginValues.Layer> overrides) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        List<SettingField> fields = descriptor.fields();
        for (SettingField f : fields) {
            if (f.defaultValue() != null) out.set(f.key(), f.defaultValue().deepCopy());
        }
        if (global != null && global.isObject()) {
            for (Map.Entry<String, JsonNode> e : global.properties()) {
                if (!e.getValue().isNull()) out.set(e.getKey(), e.getValue().deepCopy());
            }
        }
        for (PluginValues.Layer o : overrides) {
            if (o.values() == null) continue;
            for (SettingField f : fields) {
                JsonNode v = o.values().get(f.key());
                if (v != null && !v.isNull() && f.levels().contains(o.level())) out.set(f.key(), v.deepCopy());
            }
        }
        return out;
    }
}
