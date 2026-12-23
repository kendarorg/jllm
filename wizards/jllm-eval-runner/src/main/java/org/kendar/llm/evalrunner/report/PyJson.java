package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.Map;

/**
 * JSON text exactly as Python's {@code json.dumps} writes it (default separators, {@code ensure_ascii}, floats as
 * {@code repr}), so files written by the Java runners match the ones the Python runners wrote.
 */
public final class PyJson {

    public static final ObjectMapper MAPPER = new ObjectMapper();

    private PyJson() {
    }

    /** {@code json.dumps(v)}. */
    public static String dumps(JsonNode v) {
        StringBuilder b = new StringBuilder();
        write(b, v, -1, 0);
        return b.toString();
    }

    /** {@code json.dumps(v, indent=indent)}. */
    public static String dumps(JsonNode v, int indent) {
        StringBuilder b = new StringBuilder();
        write(b, v, indent, 0);
        return b.toString();
    }

    /** {@code write_json}: {@code json.dumps(v, indent=1)} to a temporary file next to {@code path}, then a replace. */
    public static void writeAtomic(Path path, JsonNode v) {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.writeString(tmp, dumps(v, 1), StandardCharsets.UTF_8);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static JsonNode read(Path path) {
        try {
            return MAPPER.readTree(path.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("unreadable " + path, e);
        }
    }

    private static void write(StringBuilder b, JsonNode v, int indent, int level) {
        if (v == null || v.isNull() || v.isMissingNode()) {
            b.append("null");
        } else if (v.isBoolean()) {
            b.append(v.booleanValue() ? "true" : "false");
        } else if (v.isIntegralNumber()) {
            b.append(v.bigIntegerValue());
        } else if (v.isNumber()) {
            double d = v.doubleValue();
            b.append(Double.isNaN(d) ? "NaN" : Double.isInfinite(d) ? (d > 0 ? "Infinity" : "-Infinity") : PyFmt.floatRepr(d));
        } else if (v.isTextual()) {
            string(b, v.textValue());
        } else if (v.isArray()) {
            if (v.isEmpty()) {
                b.append("[]");
                return;
            }
            b.append('[');
            boolean first = true;
            for (JsonNode x : v) {
                b.append(first ? "" : indent < 0 ? ", " : ",");
                newline(b, indent, level + 1);
                write(b, x, indent, level + 1);
                first = false;
            }
            newline(b, indent, level);
            b.append(']');
        } else {
            if (v.isEmpty()) {
                b.append("{}");
                return;
            }
            b.append('{');
            boolean first = true;
            for (Iterator<Map.Entry<String, JsonNode>> it = v.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                b.append(first ? "" : indent < 0 ? ", " : ",");
                newline(b, indent, level + 1);
                string(b, e.getKey());
                b.append(": ");
                write(b, e.getValue(), indent, level + 1);
                first = false;
            }
            newline(b, indent, level);
            b.append('}');
        }
    }

    private static void newline(StringBuilder b, int indent, int level) {
        if (indent >= 0) {
            b.append('\n').append(" ".repeat(indent * level));
        }
    }

    /** A JSON string with {@code ensure_ascii}: everything outside space..~ escaped. */
    private static void string(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20 || c > 0x7e) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        b.append('"');
    }
}
