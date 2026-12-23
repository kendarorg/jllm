package org.kendar.llm.web.backup;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One part of the archive. A section lists what it holds as items (identity to fingerprint) for the archive
 * ({@link #incoming}) and for the running instance ({@link #current}); the dry run compares the two. {@link #write}
 * puts the instance into the archive, {@link #apply} puts the archive into the instance, {@link #finish} runs after
 * every section was applied (what must wait for the others, such as removing roles no user has any more).
 */
abstract class Section {

    /** How a restore treats what the instance has and the archive has not. */
    enum Mode {
        /** The archive is the truth: what it does not hold is removed. */
        REPLACE,
        /** Added and overwritten, nothing removed. */
        MERGE
    }

    /** What a restore knows beyond the archive. */
    record Ctx(Mode mode, char[] passphrase) {
    }

    abstract String name();

    /** Whether the section is in the archive. */
    boolean in(Archive.Reader r) {
        return r.manifest().sections().contains(name());
    }

    /** Writes the section; returns the number of items. */
    abstract int write(Archive.Writer w) throws IOException;

    /** Items of the instance: identity to a fingerprint that is equal when the content is. */
    abstract Map<String, String> current() throws IOException;

    /** Items of the archive, with the same identities and fingerprints. */
    abstract Map<String, String> incoming(Archive.Reader r, Ctx ctx) throws IOException;

    abstract void apply(Archive.Reader r, Ctx ctx) throws IOException;

    void finish(Archive.Reader r, Ctx ctx) throws IOException {
    }

    /** Items the archive and the instance differ on, for the dry run. */
    record Diff(String section, int inArchive, int added, int replaced, int removed, int unchanged) {
    }

    final Diff diff(Archive.Reader r, Ctx ctx) throws IOException {
        Map<String, String> cur = current();
        Map<String, String> inc = incoming(r, ctx);
        int added = 0, replaced = 0, same = 0, removed = 0;
        for (var e : inc.entrySet()) {
            String c = cur.get(e.getKey());
            if (c == null) added++;
            else if (c.equals(e.getValue())) same++;
            else replaced++;
        }
        if (ctx.mode() == Mode.REPLACE) {
            for (String k : cur.keySet()) if (!inc.containsKey(k)) removed++;
        }
        return new Diff(name(), inc.size(), added, replaced, removed, same);
    }

    // ---- helpers

    /** Compact JSON with the keys of every object sorted: equal content, equal text. */
    static String canon(JsonNode n) {
        StringBuilder sb = new StringBuilder();
        canon(n, sb);
        return sb.toString();
    }

    private static void canon(JsonNode n, StringBuilder sb) {
        if (n == null || n.isNull() || n.isMissingNode()) {
            sb.append("null");
        } else if (n.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            n.fields().forEachRemaining(e -> sorted.put(e.getKey(), e.getValue()));
            sb.append('{');
            boolean first = true;
            for (var e : sorted.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Archive.MAPPER.valueToTree(e.getKey()).toString()).append(':');
                canon(e.getValue(), sb);
            }
            sb.append('}');
        } else if (n.isArray()) {
            sb.append('[');
            for (int i = 0; i < n.size(); i++) {
                if (i > 0) sb.append(',');
                canon(n.get(i), sb);
            }
            sb.append(']');
        } else {
            sb.append(n);
        }
    }

    static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n != null && n.isArray()) n.forEach(x -> out.add(x.asText()));
        return out;
    }

    static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
