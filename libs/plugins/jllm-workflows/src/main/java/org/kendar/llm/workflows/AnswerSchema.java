package org.kendar.llm.workflows;

import org.kendar.llm.harness.error.HarnessException;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JSON Schema as an answer type of a flow task: {@code "answer": {"jsonSchema": {...}}}. A deliberately small,
 * self-contained subset, so a schema written by a user can never make the engine fetch, run or loop on anything:
 *
 * <ul>
 *   <li>keywords: {@code type, enum, const, properties, required, additionalProperties, items, minItems, maxItems,
 *   uniqueItems, minProperties, maxProperties, minimum, maximum, exclusiveMinimum, exclusiveMaximum, minLength,
 *   maxLength, pattern, allOf, anyOf, oneOf, not, $ref, $defs, definitions}, plus the annotations {@code title,
 *   description, default, examples, $comment, $schema};</li>
 *   <li>{@code $ref} only to a local pointer ({@code #} or {@code #/...}); nothing is ever fetched, and {@code $id}
 *   and {@code $anchor} are not accepted;</li>
 *   <li>any other keyword is refused at save time (a typo is not silently ignored);</li>
 *   <li>limits on size, nesting, pattern length and validation effort (see the constants).</li>
 * </ul>
 */
final class AnswerSchema {
    static final int MAX_BYTES = 32 * 1024;
    static final int MAX_NESTING = 12;
    static final int MAX_NODES = 1000;
    static final int MAX_PATTERN = 200;
    static final int MAX_ENUM = 500;
    static final int MAX_ANSWER_CHARS = 1_000_000;
    static final int MAX_INSTANCE_DEPTH = 64;
    private static final int MAX_STEPS = 200_000;
    private static final long MAX_REGEX_STEPS = 2_000_000;

    private static final Set<String> TYPES = Set.of("string", "number", "integer", "boolean", "array", "object", "null");
    private static final Set<String> ANNOTATIONS = Set.of("title", "description", "default", "examples", "$comment", "$schema");
    private static final Set<String> NUMERIC = Set.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum");
    private static final Set<String> COUNTS = Set.of("minLength", "maxLength", "minItems", "maxItems", "minProperties",
            "maxProperties");
    private static final Set<String> KEYWORDS = Set.of("type", "enum", "const", "properties", "required",
            "additionalProperties", "items", "uniqueItems", "pattern", "allOf", "anyOf", "oneOf", "not", "$ref",
            "$defs", "definitions");

    private AnswerSchema() {
    }

    /** True for the answer shape {@code {"jsonSchema": {...}}}; a field called jsonSchema has a string type instead. */
    static boolean isSchema(JsonNode shape) {
        return shape.isObject() && shape.size() == 1 && shape.path("jsonSchema").isObject();
    }

    // ---- save-time check

    /** @return the problems of a schema (empty when it is acceptable); the engine never validates a schema that has any */
    static List<String> check(JsonNode schema) {
        List<String> errs = new ArrayList<>();
        if (!schema.isObject()) {
            errs.add("jsonSchema must be an object");
            return errs;
        }
        if (schema.toString().length() > MAX_BYTES) {
            errs.add("jsonSchema is larger than " + MAX_BYTES + " characters");
            return errs;
        }
        int[] nodes = {0};
        node(schema, "", 1, nodes, errs);
        if (errs.isEmpty()) refs(schema, schema, errs, 0);
        return errs;
    }

    private static void node(JsonNode s, String at, int depth, int[] nodes, List<String> errs) {
        if (errs.size() > 10) return;
        if (++nodes[0] > MAX_NODES) {
            errs.add("jsonSchema has more than " + MAX_NODES + " parts");
            return;
        }
        if (depth > MAX_NESTING) {
            errs.add("jsonSchema nests deeper than " + MAX_NESTING + " levels (at " + at + ")");
            return;
        }
        if (s.isBoolean()) return;
        String w = at.isEmpty() ? "" : at + ": ";
        if (!s.isObject()) {
            errs.add(w + "a schema is an object or true/false");
            return;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = s.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            JsonNode v = e.getValue();
            String p = at + "/" + k;
            if (ANNOTATIONS.contains(k)) continue;
            if (!KEYWORDS.contains(k) && !NUMERIC.contains(k) && !COUNTS.contains(k)) {
                errs.add(w + "keyword '" + k + "' is not supported" + (k.equals("$id") || k.equals("$anchor")
                        || k.equals("$dynamicRef") || k.equals("$recursiveRef") ? " (only local $ref is allowed)" : ""));
                continue;
            }
            switch (k) {
                case "type" -> {
                    List<JsonNode> ts = new ArrayList<>();
                    if (v.isArray()) v.forEach(ts::add); else ts.add(v);
                    if (ts.isEmpty() || ts.size() > TYPES.size()) errs.add(w + "bad 'type'");
                    for (JsonNode t : ts) if (!t.isTextual() || !TYPES.contains(t.asText())) errs.add(w + "unknown type " + t);
                }
                case "enum" -> {
                    if (!v.isArray() || v.isEmpty() || v.size() > MAX_ENUM) errs.add(w + "'enum' must be a list of 1 to " + MAX_ENUM + " values");
                }
                case "const", "uniqueItems" -> {
                    if (k.equals("uniqueItems") && !v.isBoolean()) errs.add(w + "'uniqueItems' must be true or false");
                }
                case "required" -> {
                    boolean ok = v.isArray();
                    if (ok) for (JsonNode n : v) ok &= n.isTextual();
                    if (!ok) errs.add(w + "'required' must be a list of property names");
                }
                case "pattern" -> {
                    if (!v.isTextual() || v.asText().length() > MAX_PATTERN) {
                        errs.add(w + "'pattern' must be text of at most " + MAX_PATTERN + " characters");
                    } else {
                        try {
                            Pattern.compile(v.asText());
                        } catch (RuntimeException ex) { // boundary: a pattern that does not compile is a user error
                            errs.add(w + "'pattern' is not a valid regular expression");
                        }
                    }
                }
                case "$ref" -> {
                    if (!v.isTextual() || !(v.asText().equals("#") || v.asText().startsWith("#/"))) {
                        errs.add(w + "$ref must be a local reference such as #/$defs/name; remote references are never resolved");
                    }
                }
                case "properties", "$defs", "definitions" -> {
                    if (!v.isObject()) errs.add(w + "'" + k + "' must be an object of schemas");
                    else v.fields().forEachRemaining(f -> node(f.getValue(), p + "/" + f.getKey(), depth + 1, nodes, errs));
                }
                case "items", "not" -> node(v, p, depth + 1, nodes, errs);
                case "additionalProperties" -> {
                    if (!v.isBoolean()) node(v, p, depth + 1, nodes, errs);
                }
                case "allOf", "anyOf", "oneOf" -> {
                    if (!v.isArray() || v.isEmpty()) errs.add(w + "'" + k + "' must be a non-empty list of schemas");
                    else for (int i = 0; i < v.size(); i++) node(v.get(i), p + "/" + i, depth + 1, nodes, errs);
                }
                default -> {
                    if (NUMERIC.contains(k) && !v.isNumber()) errs.add(w + "'" + k + "' must be a number");
                    if (COUNTS.contains(k) && !(v.isInt() && v.asInt() >= 0)) errs.add(w + "'" + k + "' must be a whole number >= 0");
                }
            }
        }
    }

    /** Every {@code $ref} must resolve inside the schema; a chain of references that never ends is refused. */
    private static void refs(JsonNode root, JsonNode s, List<String> errs, int depth) {
        if (!s.isObject() && !s.isArray()) return;
        if (s.isObject() && s.path("$ref").isTextual()) {
            JsonNode target = pointer(root, s.get("$ref").asText());
            if (target == null) errs.add("$ref '" + s.get("$ref").asText() + "' does not point into the schema");
            else {
                Set<String> seen = new LinkedHashSet<>();
                JsonNode cur = target;
                while (cur != null && cur.isObject() && cur.path("$ref").isTextual()) {
                    if (!seen.add(cur.get("$ref").asText())) {
                        errs.add("$ref '" + s.get("$ref").asText() + "' refers to itself without progress");
                        break;
                    }
                    cur = pointer(root, cur.get("$ref").asText());
                }
            }
        }
        for (JsonNode c : s) refs(root, c, errs, depth + 1);
    }

    private static JsonNode pointer(JsonNode root, String ref) {
        if (ref.equals("#")) return root;
        JsonNode cur = root;
        for (String raw : ref.substring(2).split("/", -1)) {
            String part = raw.replace("~1", "/").replace("~0", "~");
            cur = cur.isArray() && part.matches("[0-9]{1,6}") ? cur.get(Integer.parseInt(part)) : cur.get(part);
            if (cur == null) return null;
        }
        return cur;
    }

    // ---- validation

    /** @return the answer, parsed; @throws FlowException (SHAPE, so the step retries) when it does not fit the schema */
    static JsonNode validate(JsonNode schema, String raw) {
        if (raw == null || raw.isBlank()) throw new FlowException(FlowException.Kind.SHAPE, "Answer is empty");
        if (raw.length() > MAX_ANSWER_CHARS) {
            throw new FlowException(FlowException.Kind.SHAPE, "Answer is longer than " + MAX_ANSWER_CHARS + " characters");
        }
        JsonNode n = Json.parse(FlowRequests.AnswerShape.stripFences(raw));
        List<String> problems = check(schema);
        if (!problems.isEmpty()) throw new FlowException(FlowException.Kind.INVALID_FLOW, "Bad jsonSchema: " + problems);
        try {
            String err = new Run(schema).err(schema, n, "", 0);
            if (err != null) throw new FlowException(FlowException.Kind.SHAPE, "Answer does not fit the schema: " + err);
        } catch (Budget b) {
            throw new FlowException(FlowException.Kind.SHAPE, "Answer is too complex for the schema: " + b.getMessage());
        }
        return n;
    }

    /** The validation ran out of its budget; control flow, no stack trace. */
    private static final class Budget extends HarnessException {
        Budget(String m) {
            super(m, null, false, false);
        }
    }

    private static final class Run {
        final JsonNode root;
        int steps;

        Run(JsonNode root) {
            this.root = root;
        }

        /** The first violation, or null. */
        String err(JsonNode s, JsonNode v, String at, int depth) {
            if (++steps > MAX_STEPS) throw new Budget("more than " + MAX_STEPS + " checks");
            if (depth > MAX_INSTANCE_DEPTH * 2) throw new Budget("nesting too deep");
            if (s.isBoolean()) return s.asBoolean() ? null : where(at, "nothing is allowed here");
            if (s.has("$ref")) {
                JsonNode t = pointer(root, s.get("$ref").asText());
                String e = err(t, v, at, depth + 1);
                if (e != null) return e;
            }
            if (s.has("type") && !typeOk(s.get("type"), v)) return where(at, "must be " + s.get("type").toString().replace("\"", ""));
            if (s.has("enum") && !contains(s.get("enum"), v)) return where(at, "is not one of the allowed values");
            if (s.has("const") && !s.get("const").equals(v)) return where(at, "must equal " + s.get("const"));
            if (v.isNumber()) {
                double d = v.asDouble();
                if (s.has("minimum") && d < s.get("minimum").asDouble()) return where(at, "is below " + s.get("minimum"));
                if (s.has("maximum") && d > s.get("maximum").asDouble()) return where(at, "is above " + s.get("maximum"));
                if (s.has("exclusiveMinimum") && d <= s.get("exclusiveMinimum").asDouble()) return where(at, "must be above " + s.get("exclusiveMinimum"));
                if (s.has("exclusiveMaximum") && d >= s.get("exclusiveMaximum").asDouble()) return where(at, "must be below " + s.get("exclusiveMaximum"));
            }
            if (v.isTextual()) {
                String t = v.asText();
                int len = t.codePointCount(0, t.length());
                if (s.has("minLength") && len < s.get("minLength").asInt()) return where(at, "is shorter than " + s.get("minLength"));
                if (s.has("maxLength") && len > s.get("maxLength").asInt()) return where(at, "is longer than " + s.get("maxLength"));
                if (s.has("pattern") && !find(s.get("pattern").asText(), t)) return where(at, "does not match " + s.get("pattern").asText());
            }
            if (v.isArray()) {
                if (s.has("minItems") && v.size() < s.get("minItems").asInt()) return where(at, "has fewer than " + s.get("minItems") + " items");
                if (s.has("maxItems") && v.size() > s.get("maxItems").asInt()) return where(at, "has more than " + s.get("maxItems") + " items");
                if (s.path("uniqueItems").asBoolean(false)) {
                    Set<JsonNode> seen = new java.util.HashSet<>();
                    for (JsonNode i : v) if (!seen.add(i)) return where(at, "has a duplicate item");
                }
                if (s.has("items")) {
                    for (int i = 0; i < v.size(); i++) {
                        String e = err(s.get("items"), v.get(i), at + "/" + i, depth + 1);
                        if (e != null) return e;
                    }
                }
            }
            if (v.isObject()) {
                if (s.has("minProperties") && v.size() < s.get("minProperties").asInt()) return where(at, "has too few properties");
                if (s.has("maxProperties") && v.size() > s.get("maxProperties").asInt()) return where(at, "has too many properties");
                for (JsonNode r : s.path("required")) {
                    if (!v.has(r.asText())) return where(at + "/" + r.asText(), "is required");
                }
                JsonNode props = s.path("properties");
                for (Iterator<Map.Entry<String, JsonNode>> it = v.fields(); it.hasNext(); ) {
                    var f = it.next();
                    String p = at + "/" + f.getKey();
                    if (props.has(f.getKey())) {
                        String e = err(props.get(f.getKey()), f.getValue(), p, depth + 1);
                        if (e != null) return e;
                    } else if (s.has("additionalProperties")) {
                        String e = err(s.get("additionalProperties"), f.getValue(), p, depth + 1);
                        if (e != null) return where(p, "is not allowed" + (s.get("additionalProperties").isObject() ? " (" + e + ")" : ""));
                    }
                }
            }
            for (JsonNode c : s.path("allOf")) {
                String e = err(c, v, at, depth + 1);
                if (e != null) return e;
            }
            if (s.has("anyOf")) {
                boolean any = false;
                for (JsonNode c : s.get("anyOf")) if (err(c, v, at, depth + 1) == null) { any = true; break; }
                if (!any) return where(at, "matches none of the allowed alternatives");
            }
            if (s.has("oneOf")) {
                int n = 0;
                for (JsonNode c : s.get("oneOf")) if (err(c, v, at, depth + 1) == null) n++;
                if (n != 1) return where(at, n == 0 ? "matches none of the alternatives" : "matches more than one alternative");
            }
            if (s.has("not") && err(s.get("not"), v, at, depth + 1) == null) return where(at, "matches what is not allowed");
            return null;
        }

        private static String where(String at, String msg) {
            return (at.isEmpty() ? "the answer" : at) + " " + msg;
        }

        private static boolean typeOk(JsonNode t, JsonNode v) {
            if (t.isArray()) {
                for (JsonNode n : t) if (one(n.asText(), v)) return true;
                return false;
            }
            return one(t.asText(), v);
        }

        private static boolean one(String t, JsonNode v) {
            return switch (t) {
                case "string" -> v.isTextual();
                case "number" -> v.isNumber();
                case "integer" -> v.isIntegralNumber() || v.isNumber() && v.asDouble() == Math.rint(v.asDouble())
                        && !Double.isInfinite(v.asDouble());
                case "boolean" -> v.isBoolean();
                case "array" -> v.isArray();
                case "object" -> v.isObject();
                case "null" -> v.isNull();
                default -> false;
            };
        }

        private static boolean contains(JsonNode list, JsonNode v) {
            for (JsonNode n : list) if (n.equals(v)) return true;
            return false;
        }

        /** Regex search with a step budget, so a catastrophic pattern ends instead of hanging the run. */
        private static boolean find(String regex, String text) {
            return Pattern.compile(regex).matcher(new Bounded(text)).find();
        }
    }

    /** A CharSequence that gives up after too many reads: bounds the work of any regular expression. */
    private static final class Bounded implements CharSequence {
        private final CharSequence s;
        private final long[] left;

        Bounded(CharSequence s) {
            this(s, new long[]{MAX_REGEX_STEPS});
        }

        private Bounded(CharSequence s, long[] left) {
            this.s = s;
            this.left = left;
        }

        @Override
        public int length() {
            return s.length();
        }

        @Override
        public char charAt(int i) {
            if (--left[0] < 0) throw new Budget("a pattern took too long to check");
            return s.charAt(i);
        }

        @Override
        public CharSequence subSequence(int a, int b) {
            return new Bounded(s.subSequence(a, b), left);
        }

        @Override
        public String toString() {
            return s.toString();
        }
    }
}
