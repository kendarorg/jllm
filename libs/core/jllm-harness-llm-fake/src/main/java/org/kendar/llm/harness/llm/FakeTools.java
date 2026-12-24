package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.tools.HarnessTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Origin grouping, listing and name resolution of the tools of a request. */
final class FakeTools {
    private static final int DESCRIPTION_MAX = 80;
    private static final String MCP_PREFIX = "mcp__";

    enum Origin {TOOL, MCP, API}

    private FakeTools() {
    }

    /**
     * Built-in tools have no marker; MCP tools are named {@code mcp__<server>__<tool>}; REST API tools are named
     * {@code <api>__<operation>} and (by default) grouped under {@code Rest/<api>}.
     */
    static Origin originOf(HarnessTool t) {
        String n = t.name();
        if (n.startsWith(MCP_PREFIX)) return Origin.MCP;
        String g = t.group();
        if ((g != null && g.startsWith("Rest/")) || n.contains("__")) return Origin.API;
        return Origin.TOOL;
    }

    /** {@code server/tool} for an MCP tool, the name for the others. */
    static String displayName(HarnessTool t) {
        if (originOf(t) != Origin.MCP) return t.name();
        String rest = t.name().substring(MCP_PREFIX.length());
        int i = rest.indexOf("__");
        return i < 0 ? rest : rest.substring(0, i) + "/" + rest.substring(i + 2);
    }

    static String describe(HarnessTool t) {
        String d = t.description() == null ? "" : t.description().replaceAll("\s+", " ").trim();
        if (d.length() > DESCRIPTION_MAX) d = d.substring(0, DESCRIPTION_MAX - 1).stripTrailing() + "…";
        return d;
    }

    /** The lines of one group, filtered by case-insensitive substring of the name. */
    static List<String> lines(List<HarnessTool> tools, Origin origin, String filter) {
        String f = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (HarnessTool t : tools) {
            if (originOf(t) != origin) continue;
            String shown = displayName(t);
            if (!f.isEmpty() && !shown.toLowerCase(Locale.ROOT).contains(f)
                    && !t.name().toLowerCase(Locale.ROOT).contains(f)) continue;
            out.add(shown + " — " + describe(t));
        }
        return out;
    }

    /** First match in order tool, MCP, API. */
    static HarnessTool resolve(List<HarnessTool> tools, String name) {
        String n = name.trim().toLowerCase(Locale.ROOT);
        for (Origin o : Origin.values()) {
            for (HarnessTool t : tools) {
                if (originOf(t) != o) continue;
                if (t.name().toLowerCase(Locale.ROOT).equals(n)
                        || displayName(t).toLowerCase(Locale.ROOT).equals(n)) return t;
            }
        }
        return null;
    }

    /** One parameter of a tool schema. */
    record Param(String name, String type, boolean required, String description, List<String> values) {
        String prompt() {
            String s = name + " (" + type + (required ? ", required" : "") + ")"
                    + (description.isEmpty() ? "" : " — " + description);
            if (!values.isEmpty()) s += "\nvalues: " + String.join(", ", values);
            return s;
        }
    }

    /** All the parameters, in schema order. */
    static List<Param> params(JsonNode schema) {
        List<Param> out = new ArrayList<>();
        if (schema == null) return out;
        JsonNode props = schema.path("properties");
        List<String> required = new ArrayList<>();
        schema.path("required").forEach(r -> required.add(r.asText()));
        props.fieldNames().forEachRemaining(n -> {
            JsonNode p = props.get(n);
            JsonNode ty = p.path("type");
            String type = ty.isArray() ? ty.path(0).asText("string") : ty.asText("string");
            List<String> values = new ArrayList<>();
            p.path("enum").forEach(v -> values.add(v.asText()));
            out.add(new Param(n, type, required.contains(n), p.path("description").asText(""), values));
        });
        return out;
    }
}
