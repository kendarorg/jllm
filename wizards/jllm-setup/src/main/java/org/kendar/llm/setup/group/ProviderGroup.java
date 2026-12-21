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
    public static final List<String> TYPES = List.of("fake", "anthropic", "openai", "gemini", "ollama", "litellm");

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
        JsonNode stored = drafts.sections().get("providers");
        Set<String> loaded = loadedTypes(stored);
        for (JsonNode raw : Fields.array(in.get("providers"), "providers")) {
            ObjectNode checked = check(raw, loaded, stored);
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

    /**
     * A provider as the form sends it, for the connection test: values shown masked are taken back from the draft.
     * A new provider takes one of {@link #TYPES}; one already in the draft keeps the type it was loaded with.
     */
    public static ObjectNode check(DraftService drafts, JsonNode raw) {
        JsonNode stored = drafts.sections().get("providers");
        return check(raw, loadedTypes(stored), stored);
    }

    private static ObjectNode check(JsonNode raw, Set<String> loaded, JsonNode storedList) {
        ObjectNode given = Fields.object(raw, "A provider");
        JsonNode stored = Secrets.named(storedList, Fields.text(given, "name"));
        ObjectNode provider = Secrets.restoreMasked(given, stored);
        String name = Fields.name("A provider", Fields.text(provider, "name"));
        String type = Fields.text(provider, "type");
        if (type == null || !(TYPES.contains(type) || loaded.contains(name + "|" + type))) {
            throw SetupException.badRequest("Provider '" + name + "' needs a type, one of " + String.join(", ", TYPES));
        }
        String apiKey = Fields.text(provider, "apiKey");
        if (apiKey == null) {
            provider.remove("apiKey");
        } else if (stored == null || !apiKey.equals(stored.path("apiKey").asText(null))) {
            // a literal key already in the draft is kept as it was; the review step lists it
            Secrets.requireRef("Provider '" + name + "' apiKey", apiKey);
            provider.put("apiKey", apiKey);
        }
        Secrets.checkEntries("Provider '" + name + "' headers", provider.get("headers"),
                stored == null ? null : stored.get("headers"));
        Secrets.checkEntries("Provider '" + name + "' oauth", provider.get("oauth"),
                stored == null ? null : stored.get("oauth"));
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
