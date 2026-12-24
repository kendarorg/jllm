package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A reusable task kept in the task catalogue, outside any flow file. It carries what a flow task carries (agent, system
 * prompt, prompt, typed answer, tools, {@code before}/{@code after}/{@code instead} actions) plus a {@code version}
 * and declared variables.
 *
 * <p>Variables are written {@code {{name}}} in {@code prompt} and {@code system}. They are plain text slots: only a
 * name declared in {@code vars} is accepted, a value is substituted exactly once and is never read again as a template
 * (a value that itself contains a slot stays literal), and a value has a length limit. They cannot reach the run's
 * other data ({@code input.}, {@code steps.}, {@code user}). Running a task turns it into a one-step flow for the
 * engine, so retries, typed answers, questions, approvals and history are the flow engine's.
 */
public final class TaskDef {
    public static final int MAX_PROMPT = 100_000;
    public static final int MAX_SYSTEM = 20_000;
    public static final int MAX_VARS = 50;
    public static final int MAX_VALUE = 20_000;
    public static final int MAX_DEFAULT = 2_000;
    public static final int MAX_DESCRIPTION = 1_000;

    static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    static final Pattern VAR = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    private static final Set<String> KEYS = Set.of("name", "version", "description", "scope", "roles", "vars", "agent",
            "system", "prompt", "answer", "tools", "clarify", "before", "after", "instead", "unattended", "timeoutSeconds",
            FlowDef.ALLOWED_TOOLS);

    private final JsonNode doc;

    private TaskDef(JsonNode doc) {
        this.doc = doc;
    }

    public static TaskDef parse(String json) {
        JsonNode n = Json.parse(json);
        if (!n.isObject()) throw new FlowException(FlowException.Kind.INVALID_FLOW, "A task must be a JSON object");
        return new TaskDef(n.deepCopy());
    }

    public JsonNode doc() {
        return doc;
    }

    public String name() {
        return doc.path("name").asText("");
    }

    public int version() {
        return doc.path("version").asInt(0);
    }

    public String scope() {
        return doc.path("scope").asText("personal");
    }

    /** The tool limit of the task, null when none; see {@link FlowDef#allowedTools()}. */
    public List<String> allowedTools() {
        return FlowDef.allowedToolsOf(doc);
    }

    /** A name is a path component of the file store: letters, digits, dot, dash and underscore, no leading dot. */
    public static String checkName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW,
                    "Bad task name '" + name + "': 1-64 letters, digits, '.', '-' or '_', starting with a letter or digit");
        }
        return name;
    }

    /** The declared variables with their defaults (null: required). */
    public Map<String, String> vars() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = doc.path("vars").fields(); it.hasNext(); ) {
            var e = it.next();
            out.put(e.getKey(), e.getValue().has("default") ? e.getValue().get("default").asText() : null);
        }
        return out;
    }

    /** @return the problems of the definition itself (the flow-level checks are made on {@link #toFlow}) */
    public List<String> check() {
        List<String> errs = new ArrayList<>();
        try {
            checkName(name());
        } catch (FlowException e) {
            errs.add(e.getMessage());
        }
        for (Iterator<String> it = doc.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!KEYS.contains(k)) errs.add("unknown field '" + k + "'");
        }
        if (!doc.path("version").isInt() || doc.path("version").asInt() < 1) errs.add("'version' must be a whole number >= 1");
        if (doc.has("description") && !(doc.get("description").isTextual() && doc.get("description").asText().length() <= MAX_DESCRIPTION)) {
            errs.add("'description' must be text of at most " + MAX_DESCRIPTION + " characters");
        }
        errs.addAll(FlowValidator.checkAllowedTools(doc));
        JsonNode vars = doc.path("vars");
        if (doc.has("vars") && !vars.isObject()) {
            errs.add("'vars' must be an object of variable names");
        } else if (vars.size() > MAX_VARS) {
            errs.add("more than " + MAX_VARS + " variables");
        } else {
            for (Iterator<Map.Entry<String, JsonNode>> it = vars.fields(); it.hasNext(); ) {
                var e = it.next();
                if (!VAR.matcher(e.getKey()).matches()) errs.add("variable name '" + e.getKey() + "' must be letters, digits and _");
                if (!e.getValue().isObject()) {
                    errs.add("variable '" + e.getKey() + "' must be an object (may be empty)");
                } else if (e.getValue().has("default") && !(e.getValue().get("default").isValueNode()
                        && !e.getValue().get("default").isNull() && e.getValue().get("default").asText().length() <= MAX_DEFAULT)) {
                    errs.add("default of '" + e.getKey() + "' must be text of at most " + MAX_DEFAULT + " characters");
                }
            }
        }
        if (!doc.path("prompt").isTextual()) errs.add("no prompt");
        else if (doc.get("prompt").asText().length() > MAX_PROMPT) errs.add("prompt is longer than " + MAX_PROMPT + " characters");
        if (doc.has("system") && !(doc.get("system").isTextual() && doc.get("system").asText().length() <= MAX_SYSTEM)) {
            errs.add("'system' must be text of at most " + MAX_SYSTEM + " characters");
        }
        for (String f : new String[]{"prompt", "system"}) {
            if (doc.path(f).isTextual()) slots(doc.get(f).asText(), f, vars, errs);
        }
        return errs;
    }

    /** Every slot must name a declared variable; no dotted path, no empty slot, no unclosed slot. */
    private static void slots(String text, String field, JsonNode vars, List<String> errs) {
        int i = 0;
        while (true) {
            int s = text.indexOf("{{", i);
            if (s < 0) return;
            int e = text.indexOf("}}", s);
            if (e < 0) {
                errs.add(field + " has an unclosed {{");
                return;
            }
            String n = text.substring(s + 2, e).trim();
            if (!VAR.matcher(n).matches()) errs.add(field + " has the slot {{" + n + "}}: a variable is a plain name");
            else if (!vars.has(n)) errs.add(field + " uses the variable '" + n + "', which is not declared in vars");
            i = e + 2;
        }
    }

    /** The values the run starts with: declared names only, text only, within limits, defaults filled in. */
    public Map<String, String> bind(JsonNode given) {
        Map<String, String> declared = vars();
        Map<String, String> out = new LinkedHashMap<>();
        if (given != null && !given.isNull() && !given.isMissingNode()) {
            if (!given.isObject()) throw new FlowException(FlowException.Kind.INVALID_FLOW, "'vars' must be an object");
            for (Iterator<Map.Entry<String, JsonNode>> it = given.fields(); it.hasNext(); ) {
                var e = it.next();
                if (!declared.containsKey(e.getKey())) {
                    throw new FlowException(FlowException.Kind.INVALID_FLOW, "Task '" + name() + "' has no variable '" + e.getKey() + "'");
                }
                if (!e.getValue().isValueNode() || e.getValue().isNull()) {
                    throw new FlowException(FlowException.Kind.INVALID_FLOW,
                            "Variable '" + e.getKey() + "' must be text, a number or true/false");
                }
                String v = e.getValue().asText();
                if (v.length() > MAX_VALUE) {
                    throw new FlowException(FlowException.Kind.LIMIT,
                            "Variable '" + e.getKey() + "' is longer than " + MAX_VALUE + " characters");
                }
                out.put(e.getKey(), v);
            }
        }
        for (var d : declared.entrySet()) {
            if (out.containsKey(d.getKey())) continue;
            if (d.getValue() == null) {
                throw new FlowException(FlowException.Kind.INVALID_FLOW,
                        "Variable '" + d.getKey() + "' of task '" + name() + "' has no value");
            }
            out.put(d.getKey(), d.getValue());
        }
        return out;
    }

    /**
     * The one-step flow that runs this task. The prompt keeps its slots (as {@code {{input.name}}}, rendered once by the
     * flow engine); the system prompt, which the engine does not render, is substituted here, also once.
     */
    public FlowDef toFlow(Map<String, String> values) {
        ObjectNode t = Json.M.createObjectNode();
        for (String k : new String[]{"agent", "answer", "tools", "clarify", "before", "after", "instead", "timeoutSeconds"}) {
            if (doc.has(k)) t.set(k, doc.get(k).deepCopy());
        }
        t.put("prompt", rewrite(doc.path("prompt").asText(""), null));
        t.put("system", rewrite(doc.path("system").asText(""), values));
        ObjectNode f = Json.M.createObjectNode();
        f.put("name", "task:" + name()).put("scope", scope()).put("start", "run");
        ObjectNode ref = f.putObject("task");
        ref.put("name", name()).put("version", version());
        if (doc.path("unattended").asBoolean(false)) f.put("unattended", true);
        if (doc.has("roles")) f.set("roles", doc.get("roles").deepCopy());
        if (doc.has(FlowDef.ALLOWED_TOOLS)) f.set(FlowDef.ALLOWED_TOOLS, doc.get(FlowDef.ALLOWED_TOOLS).deepCopy());
        f.putObject("tasks").set("run", t);
        ObjectNode steps = f.putObject("steps");
        steps.putObject("run").put("type", "task").put("task", "run").put("next", "done");
        steps.putObject("done").put("type", "finish").put("resultFrom", "steps.run");
        return FlowDef.parse(f.toString());
    }

    /** With values: substituted. Without: each slot becomes the flow slot {{input.name}}. */
    private static String rewrite(String text, Map<String, String> values) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (true) {
            int s = text.indexOf("{{", i);
            if (s < 0) return out.append(text, i, text.length()).toString();
            int e = text.indexOf("}}", s);
            String n = text.substring(s + 2, e).trim();
            out.append(text, i, s).append(values == null ? "{{input." + n + "}}" : values.get(n));
            i = e + 2;
        }
    }
}
