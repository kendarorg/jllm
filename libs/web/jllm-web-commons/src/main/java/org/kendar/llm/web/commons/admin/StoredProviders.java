package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.EnvReferences;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;

/**
 * The one write path of the provider settings an administrator edits at runtime: the {@code providers} and
 * {@code defaultProvider} sections of the {@link SettingsSink}. The global settings document of the configuration
 * provider ({@code settings.json}, the global layer) is only read, as the initial value: a stored section wins over it
 * when there is one, so the first write of {@code providers} (always the whole list, read from the effective value)
 * moves everything an older deployment kept in the global document into the sink.
 */
public final class StoredProviders {

    public static final String PROVIDERS = "providers";
    public static final String DEFAULT_PROVIDER = "defaultProvider";

    private final VirtualConfigProvider config;
    private final SettingsSink sink;

    public StoredProviders(VirtualConfigProvider config, SettingsSink sink) {
        if (sink == null) throw new IllegalStateException("The provider settings need a settings sink");
        this.config = config;
        this.sink = sink;
    }

    /** A copy of the effective {@code providers}: the stored section, else the one of the global document. */
    public ArrayNode providers() {
        JsonNode p = sink.get(PROVIDERS).orElseGet(() -> config.settingsDocument().path(PROVIDERS));
        return p instanceof ArrayNode a ? a.deepCopy() : JsonNodeFactory.instance.arrayNode();
    }

    /** The effective default provider name, or null. */
    public String defaultProvider() {
        JsonNode d = sink.get(DEFAULT_PROVIDER).orElseGet(() -> config.settingsDocument().path(DEFAULT_PROVIDER));
        return d.isTextual() && !d.asText().isBlank() ? d.asText() : null;
    }

    /**
     * Stores the whole list.
     *
     * @throws IllegalArgumentException for an environment reference the allowlist does not list
     */
    public void putProviders(ArrayNode list) {
        EnvReferences.check(list, config.envAllow());
        sink.put(PROVIDERS, list);
    }

    /**
     * Stores the default provider; null or blank clears it (an empty value when the global document has one, which
     * the stored section then overrides).
     */
    public void putDefaultProvider(String name) {
        if (name == null || name.isBlank()) {
            if (config.settingsDocument().hasNonNull(DEFAULT_PROVIDER)) {
                sink.put(DEFAULT_PROVIDER, JsonNodeFactory.instance.textNode(""));
            } else {
                sink.remove(DEFAULT_PROVIDER);
            }
        } else {
            sink.put(DEFAULT_PROVIDER, JsonNodeFactory.instance.textNode(name));
        }
    }

    /**
     * Writes {@code providers} and {@code defaultProvider} of a settings document taken whole: each key present is
     * stored, each absent one removed from the sink.
     */
    public void putFrom(ObjectNode doc) {
        JsonNode p = doc.get(PROVIDERS);
        if (p instanceof ArrayNode a) putProviders(a);
        else if (p == null || p.isNull()) sink.remove(PROVIDERS);
        else throw new IllegalArgumentException("providers must be an array");
        JsonNode d = doc.get(DEFAULT_PROVIDER);
        if (d == null || d.isNull()) sink.remove(DEFAULT_PROVIDER);
        else if (d.isTextual()) putDefaultProvider(d.asText());
        else throw new IllegalArgumentException("defaultProvider must be a string");
    }

    /** Checks the shape {@link #putFrom} needs, writing nothing. */
    public static void check(ObjectNode doc) {
        JsonNode p = doc.get(PROVIDERS);
        if (p != null && !p.isNull() && !p.isArray()) throw new IllegalArgumentException("providers must be an array");
        JsonNode d = doc.get(DEFAULT_PROVIDER);
        if (d != null && !d.isNull() && !d.isTextual()) {
            throw new IllegalArgumentException("defaultProvider must be a string");
        }
    }

    /** {@code doc} (a copy of the global document) with the effective {@code providers} and {@code defaultProvider}. */
    public ObjectNode overlay(JsonNode doc) {
        ObjectNode out = doc != null && doc.isObject() ? (ObjectNode) doc.deepCopy() : JsonNodeFactory.instance.objectNode();
        sink.get(PROVIDERS).ifPresent(v -> out.set(PROVIDERS, v));
        sink.get(DEFAULT_PROVIDER).ifPresent(v -> out.set(DEFAULT_PROVIDER, v));
        return out;
    }
}
