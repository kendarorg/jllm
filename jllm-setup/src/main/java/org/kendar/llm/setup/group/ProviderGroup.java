package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Group 1: the model providers and the default one. Saved as the {@code providers} and {@code defaultProvider} sections. */
public final class ProviderGroup {

    /** The provider types the wizard offers for a new provider; a loaded draft may hold other types, kept as they are. */
    public static final List<String> TYPES = List.of("anthropic", "openai", "gemini", "ollama", "litellm");

    public ObjectNode get(DraftService drafts) {
        Map<String, JsonNode> sections = drafts.sections();
        ObjectNode out = Fields.MAPPER.createObjectNode();
        ArrayNode list = out.putArray("providers");
        list.addAll(Fields.elements(sections.get("providers")).stream().map(Secrets::masked).toList());
        JsonNode def = sections.get("defaultProvider");
        out.put("defaultProvider", def != null && def.isTextual() ? def.asText() : null);
        return out;
    }

    public void put(DraftService drafts, JsonNode body) {
        ObjectNode in = Fields.object(body, "The providers");
        ArrayNode list = Fields.MAPPER.createArrayNode();
        Set<String> names = new HashSet<>();
        Set<String> loaded = loadedTypes(drafts.sections().get("providers"));
        for (JsonNode raw : Fields.array(in.get("providers"), "providers")) {
            ObjectNode checked = check(raw, loaded);
            String name = checked.get("name").asText();
            if (!names.add(name)) {
                throw SetupException.badRequest("Two providers are named '" + name + "'");
            }
            list.add(checked);
        }
        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        if (list.isEmpty()) {
            sections.remove("providers");
            sections.remove("defaultProvider");
        } else {
            String def = defaultName(Fields.text(in, "defaultProvider"), list, names);
            sections.put("providers", list);
            sections.put("defaultProvider", TextNode.valueOf(def));
        }
        drafts.save(sections);
    }

    /** A new provider takes one of {@link #TYPES}; one already in the draft keeps the type it was loaded with. */
    public static ObjectNode check(JsonNode raw) {
        return check(raw, Set.of());
    }

    private static ObjectNode check(JsonNode raw, Set<String> loaded) {
        ObjectNode provider = Fields.object(raw, "A provider").deepCopy();
        String name = Fields.name("A provider", Fields.text(provider, "name"));
        String type = Fields.text(provider, "type");
        if (type == null || !(TYPES.contains(type) || loaded.contains(name + "|" + type))) {
            throw SetupException.badRequest("Provider '" + name + "' needs a type, one of " + String.join(", ", TYPES));
        }
        String apiKey = Fields.text(provider, "apiKey");
        if (apiKey == null) {
            provider.remove("apiKey");
        } else {
            Secrets.requireRef("Provider '" + name + "' apiKey", apiKey);
            provider.put("apiKey", apiKey);
        }
        Secrets.checkEntries("Provider '" + name + "' headers", provider.get("headers"));
        Secrets.checkEntries("Provider '" + name + "' oauth", provider.get("oauth"));
        Fields.convert(provider, ProviderSettings.class, "Provider '" + name + "'");
        return provider;
    }

    private static Set<String> loadedTypes(JsonNode stored) {
        return Fields.elements(stored).stream()
                .map(p -> p.path("name").asText() + "|" + p.path("type").asText())
                .collect(Collectors.toSet());
    }

    private static String defaultName(String chosen, ArrayNode list, Set<String> names) {
        String def = chosen;
        if (def == null) {
            if (list.size() > 1) {
                throw SetupException.badRequest("Choose which provider is the default");
            }
            def = list.get(0).get("name").asText();
        }
        if (!names.contains(def)) {
            throw SetupException.badRequest("The default provider '" + def + "' is not in the list");
        }
        return def;
    }
}
