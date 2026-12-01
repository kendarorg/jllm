package org.kendar.llm.harness.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The tools a user switched off for their runs of a flow, kept in the user's profile. Narrowing only: a switch can never
 * give a tool the role, the flow's {@code allowedTools} or the task did not. The user edits it for themselves; the
 * limit set by an administrator is in the flow definition, never here.
 *
 * @param disabled per flow key ({@link #key}) the tool name patterns ({@code *} = any run of characters) that are off;
 *                 a flow without an entry has nothing off
 */
public record FlowToolSwitches(Map<String, List<String>> disabled) {
    public static final int MAX_FLOWS = 500;
    public static final int MAX_TOOLS = 200;
    public static final int MAX_PATTERN = 200;

    /** {@code personal/<flow>} or {@code global/<flow>}; a catalogue task runs as the flow {@code task:<name>}. */
    private static final Pattern KEY = Pattern.compile("(personal|global)/[A-Za-z0-9:._@-]{1,130}");

    public static final FlowToolSwitches NONE = new FlowToolSwitches(Map.of());

    public FlowToolSwitches {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (disabled != null) {
            if (disabled.size() > MAX_FLOWS) throw new IllegalArgumentException("More than " + MAX_FLOWS + " flows");
            disabled.forEach((k, v) -> {
                checkKey(k);
                List<String> l = check(v);
                if (!l.isEmpty()) out.put(k, l);
            });
        }
        disabled = java.util.Collections.unmodifiableMap(out);
    }

    /** The key of a flow: its scope and name. */
    public static String key(String scope, String name) {
        return scope + "/" + name;
    }

    /** @throws IllegalArgumentException when {@code key} is not {@code personal/<name>} or {@code global/<name>} */
    public static void checkKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Bad flow key '" + key + "': use personal/<name> or global/<name>");
        }
    }

    /**
     * The normalized list: trimmed, no blank, no duplicate.
     *
     * @throws IllegalArgumentException on a pattern longer than {@value #MAX_PATTERN}, a control character, or more than
     *                                  {@value #MAX_TOOLS} entries
     */
    public static List<String> check(List<String> patterns) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (patterns != null) {
            for (String p : patterns) {
                if (p == null) throw new IllegalArgumentException("A tool pattern must be text");
                String t = p.strip();
                if (t.isEmpty()) continue;
                if (t.length() > MAX_PATTERN) throw new IllegalArgumentException("A tool pattern is longer than " + MAX_PATTERN);
                if (t.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("A tool pattern holds a control character");
                }
                out.add(t);
            }
        }
        if (out.size() > MAX_TOOLS) throw new IllegalArgumentException("More than " + MAX_TOOLS + " tool patterns for one flow");
        return List.copyOf(out);
    }

    /** What is off for the flow; empty when nothing. */
    public List<String> of(String key) {
        return disabled.getOrDefault(key, List.of());
    }

    /** These switches with the flow's list replaced; an empty list removes the entry. */
    public FlowToolSwitches with(String key, List<String> patterns) {
        Map<String, List<String>> m = new LinkedHashMap<>(disabled);
        m.put(key, patterns);
        return new FlowToolSwitches(m);
    }

    /** These switches without the flow's entry. */
    public FlowToolSwitches without(String key) {
        Map<String, List<String>> m = new LinkedHashMap<>(disabled);
        m.remove(key);
        return new FlowToolSwitches(m);
    }

    public boolean isEmpty() {
        return disabled.isEmpty();
    }

    /** Reads the JSON form {@code {"<key>": ["pattern", ...]}}; null or missing = none. */
    public static FlowToolSwitches fromJson(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return NONE;
        if (!n.isObject()) throw new IllegalArgumentException("flowTools must be an object");
        Map<String, List<String>> m = new LinkedHashMap<>();
        n.fields().forEachRemaining(e -> {
            if (!e.getValue().isArray()) throw new IllegalArgumentException("flowTools '" + e.getKey() + "' must be a list");
            List<String> l = new ArrayList<>();
            e.getValue().forEach(x -> {
                if (!x.isTextual()) throw new IllegalArgumentException("A tool pattern must be text");
                l.add(x.asText());
            });
            m.put(e.getKey(), l);
        });
        return new FlowToolSwitches(m);
    }

    public ObjectNode toJson() {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        disabled.forEach((k, v) -> {
            var a = o.putArray(k);
            v.forEach(a::add);
        });
        return o;
    }
}
