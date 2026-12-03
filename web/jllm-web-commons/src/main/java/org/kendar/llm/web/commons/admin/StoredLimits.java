package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The one write path of the {@code execution} and {@code loop} sections an administrator edits at runtime (the run
 * limits): sections of the {@link SettingsSink}. The global settings document is only read, as the initial value.
 * <p>
 * The harness merges a stored section per key over the one of the global document, so the effective section is that
 * merge, and a write stores the whole new effective section (the first write copies what the global document has).
 * A key the global document sets and the new section does not is stored as {@code null}: the merge then drops the
 * global value and the default applies.
 */
public final class StoredLimits {

    public static final String EXECUTION = "execution";
    public static final String LOOP = "loop";
    public static final List<String> SECTIONS = List.of(EXECUTION, LOOP);

    private final VirtualConfigProvider config;
    private final SettingsSink sink;

    public StoredLimits(VirtualConfigProvider config, SettingsSink sink) {
        if (sink == null) throw new IllegalStateException("The run limits need a settings sink");
        this.config = config;
        this.sink = sink;
    }

    /** A copy of the effective section: the stored one merged per key over the one of the global document. */
    public ObjectNode section(String name) {
        JsonNode global = config.settingsDocument().path(name);
        ObjectNode out = global instanceof ObjectNode o ? o.deepCopy() : JsonNodeFactory.instance.objectNode();
        sink.get(name).ifPresent(stored -> merge(out, stored));
        return withoutNulls(out);
    }

    /** {@code doc} (a copy of the global document) with the effective {@code execution} and {@code loop}. */
    public ObjectNode overlay(JsonNode doc) {
        ObjectNode out = doc != null && doc.isObject() ? (ObjectNode) doc.deepCopy() : JsonNodeFactory.instance.objectNode();
        for (String name : SECTIONS) {
            if (sink.get(name).isEmpty()) continue;
            ObjectNode s = section(name);
            if (s.isEmpty()) out.remove(name);
            else out.set(name, s);
        }
        return out;
    }

    /** Stores {@code effective} as the new effective section {@code name} (empty: nothing set, the defaults apply). */
    public void put(String name, ObjectNode effective) {
        JsonNode global = config.settingsDocument().path(name);
        ObjectNode stored = masked(effective, global);
        if (stored.isEmpty()) sink.remove(name);
        else sink.put(name, stored);
    }

    /**
     * Writes {@code execution} and {@code loop} of a settings document taken whole: each key present is stored, each
     * absent one removed from the sink.
     */
    public void putFrom(ObjectNode doc) {
        for (String name : SECTIONS) {
            JsonNode v = doc.get(name);
            if (v instanceof ObjectNode o) put(name, o);
            else if (v == null || v.isNull()) sink.remove(name);
            else throw new IllegalArgumentException(name + " must be an object");
        }
    }

    /** Checks the shape {@link #putFrom} needs, writing nothing. */
    public static void check(ObjectNode doc) {
        for (String name : SECTIONS) {
            JsonNode v = doc.get(name);
            if (v != null && !v.isNull() && !v.isObject()) throw new IllegalArgumentException(name + " must be an object");
        }
    }

    /** {@code wanted} with a {@code null} for each key {@code global} sets and {@code wanted} does not (per object). */
    private static ObjectNode masked(ObjectNode wanted, JsonNode global) {
        ObjectNode out = wanted.deepCopy();
        if (!(global instanceof ObjectNode g)) return out;
        for (Iterator<Map.Entry<String, JsonNode>> it = g.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            if (e.getValue().isNull()) continue;
            JsonNode w = out.get(e.getKey());
            if (w == null || w.isNull()) out.putNull(e.getKey());
            else if (w instanceof ObjectNode wo && e.getValue().isObject()) out.set(e.getKey(), masked(wo, e.getValue()));
        }
        return out;
    }

    /** Merges {@code over} into {@code base} as the settings layers merge: objects per key, other values replaced. */
    private static void merge(ObjectNode base, JsonNode over) {
        if (!(over instanceof ObjectNode o)) return;
        for (Iterator<Map.Entry<String, JsonNode>> it = o.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode existing = base.get(e.getKey());
            if (existing instanceof ObjectNode eo && e.getValue() instanceof ObjectNode) merge(eo, e.getValue());
            else base.set(e.getKey(), e.getValue().deepCopy());
        }
    }

    private static ObjectNode withoutNulls(ObjectNode node) {
        for (Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> e = it.next();
            if (e.getValue().isNull()) it.remove();
            else if (e.getValue() instanceof ObjectNode o) withoutNulls(o);
        }
        return node;
    }
}
