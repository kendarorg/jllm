package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.tools.HarnessTool;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * The state machine behind the fake provider: canned queue, canned builder and the pending {@code !use} flow. One
 * instance serves the whole session; it is a pure function of the sequence of inputs, so it can be rebuilt by feeding
 * it the user turns of a conversation again.
 */
final class FakeScript {

    static final String HELP = String.join("\n",
            "Commands (case-insensitive, any other input is echoed):",
            "!help — this text",
            "!list [all] — the tools, MCP tools and APIs the agent may use",
            "!list tools|mcp|apis [filter] — one group, names containing the filter",
            "!use <name> — ask the parameters one by one, then call the tool (!null = JSON null, !cancel = abort)",
            "!cannedlist <json array> — replace the canned responses; the first is the reply to this command",
            "!latency [ms] — show or set the delay before each reply and between stream chunks",
            "!canned — record canned responses, one per message; !canned end plays them, !canned clear drops them");

    /** A turn of the conversation: the user text, or the results of the tool calls of the previous reply. */
    record Input(String text, boolean toolResult) {
        static Input text(String t) {
            return new Input(t, false);
        }

        static Input result(String t) {
            return new Input(t, true);
        }
    }

    private enum Awaiting {NONE, USE, CANNED}

    private final ObjectMapper mapper;
    private final Deque<JsonNode> canned = new ArrayDeque<>();
    private List<JsonNode> building;
    private Awaiting awaiting = Awaiting.NONE;
    private HarnessTool useTool;
    private List<FakeTools.Param> useParams;
    private ObjectNode useValues;

    private volatile long latencyMs;

    FakeScript(ObjectMapper mapper, long latencyMs) {
        this.mapper = mapper;
        this.latencyMs = Math.max(0, latencyMs);
    }

    long latencyMs() {
        return latencyMs;
    }

    synchronized FakeReply step(Input in, List<HarnessTool> tools) {
        return doStep(in, tools == null ? List.of() : tools);
    }

    private FakeReply doStep(Input in, List<HarnessTool> tools) {
        String text = in.text() == null ? "" : in.text();
        if (in.toolResult()) {
            Awaiting a = awaiting;
            awaiting = Awaiting.NONE;
            if (a == Awaiting.CANNED && !canned.isEmpty()) return nextCanned();
            return FakeReply.text(text);
        }
        if (useTool != null) return answer(text);
        String trimmed = text.trim();
        if (building != null) {
            if (trimmed.equalsIgnoreCase("!canned end")) return endBuilder();
            building.add(entryOf(text));
            return FakeReply.text("Next canned response");
        }
        if (!trimmed.startsWith("!")) {
            if (!canned.isEmpty()) return nextCanned();
            return FakeReply.text("echo " + text);
        }
        int sp = indexOfSpace(trimmed);
        String cmd = (sp < 0 ? trimmed : trimmed.substring(0, sp)).toLowerCase(Locale.ROOT);
        String arg = sp < 0 ? "" : trimmed.substring(sp + 1).trim();
        return switch (cmd) {
            case "!list" -> FakeReply.text(list(tools, arg));
            case "!use" -> use(tools, arg);
            case "!latency" -> FakeReply.text(latency(arg));
            case "!cannedlist" -> cannedList(arg);
            case "!canned" -> canned(arg);
            default -> FakeReply.text(HELP);
        };
    }

    private static int indexOfSpace(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isWhitespace(s.charAt(i))) return i;
        return -1;
    }

    // ---- !list

    private static String list(List<HarnessTool> tools, String arg) {
        String[] parts = arg.isEmpty() ? new String[0] : arg.split("\\s+", 2);
        String first = parts.length == 0 ? "" : parts[0].toLowerCase(Locale.ROOT);
        String filter = parts.length > 1 ? parts[1] : "";
        List<FakeTools.Origin> groups;
        switch (first) {
            case "", "all" -> groups = List.of(FakeTools.Origin.values());
            case "tools" -> groups = List.of(FakeTools.Origin.TOOL);
            case "mcp" -> groups = List.of(FakeTools.Origin.MCP);
            case "apis", "api" -> groups = List.of(FakeTools.Origin.API);
            default -> {
                groups = List.of(FakeTools.Origin.values());
                filter = arg;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (FakeTools.Origin o : groups) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(switch (o) {
                case TOOL -> "Tools:";
                case MCP -> "MCP:";
                case API -> "APIs:";
            });
            List<String> lines = FakeTools.lines(tools, o, filter);
            if (lines.isEmpty()) sb.append("\n(none)");
            for (String l : lines) sb.append('\n').append(l);
        }
        return sb.toString();
    }

    private String latency(String arg) {
        if (arg.isEmpty()) return "Latency: " + latencyMs + " ms";
        try {
            int ms = Integer.parseInt(arg);
            if (ms >= 0) {
                latencyMs = ms;
                return "Latency set to " + ms + " ms";
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        return "Invalid latency: " + arg + " (expected a non-negative integer of milliseconds)";
    }

    // ---- !use

    private FakeReply use(List<HarnessTool> tools, String name) {
        HarnessTool t = name.isEmpty() ? null : FakeTools.resolve(tools, name);
        if (t == null) return FakeReply.text("Unknown tool/mcp/api: " + name + "\nUse !list to see what is available.");
        useTool = t;
        useParams = FakeTools.params(t.inputSchema());
        useValues = mapper.createObjectNode();
        return nextPromptOrCall();
    }

    private FakeReply nextPromptOrCall() {
        if (useValues.size() < useParams.size()) return FakeReply.text(useParams.get(useValues.size()).prompt());
        HarnessTool t = useTool;
        ObjectNode input = useValues;
        clearUse();
        awaiting = Awaiting.USE;
        return FakeReply.tools("", List.of(new FakeReply.ToolUse(t.name(), input)), "tool_use");
    }

    private void clearUse() {
        useTool = null;
        useParams = null;
        useValues = null;
    }

    private FakeReply answer(String text) {
        String t = text.trim();
        if (t.equalsIgnoreCase("!cancel")) {
            clearUse();
            return FakeReply.text("Cancelled");
        }
        FakeTools.Param p = useParams.get(useValues.size());
        if (t.equalsIgnoreCase("!null")) useValues.putNull(p.name());
        else useValues.set(p.name(), coerce(p.type(), text));
        return nextPromptOrCall();
    }

    private JsonNode coerce(String type, String text) {
        String t = text.trim();
        try {
            switch (type) {
                case "integer" -> {
                    return mapper.getNodeFactory().numberNode(Long.parseLong(t));
                }
                case "number" -> {
                    JsonNode n = mapper.readTree(t);
                    if (n != null && n.isNumber()) return n;
                }
                case "boolean" -> {
                    if (t.equalsIgnoreCase("true")) return mapper.getNodeFactory().booleanNode(true);
                    if (t.equalsIgnoreCase("false")) return mapper.getNodeFactory().booleanNode(false);
                }
                case "object", "array" -> {
                    JsonNode n = mapper.readTree(t);
                    if (n != null && (type.equals("object") ? n.isObject() : n.isArray())) return n;
                }
                default -> {
                }
            }
        } catch (IOException | NumberFormatException e) {
            // not parseable as the schema type: taken as typed
        }
        return mapper.getNodeFactory().textNode(text);
    }

    // ---- canned

    private FakeReply cannedList(String arg) {
        JsonNode n;
        try {
            n = mapper.readTree(arg);
        } catch (IOException e) {
            return FakeReply.text("Invalid JSON: " + e.getMessage());
        }
        if (n == null || !n.isArray()) return FakeReply.text("Invalid JSON: expected an array");
        canned.clear();
        n.forEach(canned::add);
        if (canned.isEmpty()) return FakeReply.text("No canned responses entered");
        return nextCanned();
    }

    private FakeReply canned(String arg) {
        switch (arg.toLowerCase(Locale.ROOT)) {
            case "" -> {
                building = new ArrayList<>();
                return FakeReply.text("Next canned response");
            }
            case "clear" -> {
                canned.clear();
                return FakeReply.text("Canned responses cleared");
            }
            case "end" -> {
                return FakeReply.text("No canned response builder is open");
            }
            default -> {
                return FakeReply.text(HELP);
            }
        }
    }

    private FakeReply endBuilder() {
        List<JsonNode> entries = building;
        building = null;
        if (entries.isEmpty()) return FakeReply.text("No canned responses entered");
        canned.clear();
        canned.addAll(entries);
        return FakeReply.text("Canned responses set: " + entries.size());
    }

    private JsonNode entryOf(String text) {
        try {
            JsonNode n = mapper.readTree(text.trim());
            if (n != null && n.isObject()) return n;
        } catch (IOException e) {
            // a plain string
        }
        return mapper.getNodeFactory().textNode(text);
    }

    private FakeReply nextCanned() {
        JsonNode e = canned.poll();
        if (e == null) return FakeReply.text("");
        if (!e.isObject()) return FakeReply.text(e.isTextual() ? e.asText() : e.toString());
        JsonNode err = e.path("error");
        if (err.isObject()) return FakeReply.error(err.path("status").asInt(500), err.path("message").asText(""));
        List<FakeReply.ToolUse> uses = new ArrayList<>();
        JsonNode tu = e.path("toolUses");
        if (tu.isArray()) {
            for (JsonNode u : tu) {
                JsonNode in = u.has("input") ? u.get("input") : mapper.createObjectNode();
                uses.add(new FakeReply.ToolUse(u.path("name").asText(), in));
            }
        }
        String stop = e.path("stopReason").asText(uses.isEmpty() ? "end_turn" : "tool_use");
        if (!uses.isEmpty()) awaiting = Awaiting.CANNED;
        return FakeReply.tools(e.path("text").asText(""), uses, stop);
    }

    // ---- replay

    /** The inputs of a conversation, oldest first: one per user message. */
    static List<Input> inputsOf(ArrayNode messages) {
        List<Input> out = new ArrayList<>();
        for (JsonNode m : messages) {
            if (!"user".equals(m.path("role").asText())) continue;
            JsonNode c = m.path("content");
            if (c.isTextual()) {
                out.add(Input.text(c.asText()));
                continue;
            }
            StringBuilder text = new StringBuilder();
            StringBuilder results = new StringBuilder();
            boolean hasResult = false;
            for (JsonNode b : c) {
                String type = b.path("type").asText();
                if ("tool_result".equals(type)) {
                    hasResult = true;
                    if (results.length() > 0) results.append('\n');
                    results.append(textOf(b.path("content")));
                } else if ("text".equals(type)) {
                    text.append(b.path("text").asText());
                }
            }
            out.add(hasResult ? Input.result(results.toString()) : Input.text(text.toString()));
        }
        return out;
    }

    private static String textOf(JsonNode c) {
        if (c.isTextual()) return c.asText();
        StringBuilder sb = new StringBuilder();
        for (JsonNode b : c) if (b.has("text")) sb.append(b.get("text").asText());
        return sb.toString();
    }
}
