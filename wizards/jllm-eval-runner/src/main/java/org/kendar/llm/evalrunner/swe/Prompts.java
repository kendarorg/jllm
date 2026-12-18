package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.report.PyJson;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * What the agent is told: only the issue text, no hints, no tests, no file names. Fake modes replace the issue by a
 * {@code !cannedlist} script for the fake provider: they check the chain (CLI, tool gate, workdir, diff, scoring), not
 * whether an issue is solved.
 * <ul>
 *     <li>{@code gold}: applies the instance's gold {@code patch} through {@code write_file} + {@code bash};</li>
 *     <li>{@code noop}: answers {@code done} only (empty patch);</li>
 *     <li>{@code edits}: writes the files of the instance field {@code fake_edits} (offline fixture tests).</li>
 * </ul>
 */
public final class Prompts {

    public static final List<String> FAKE_MODES = List.of("gold", "noop", "edits");
    public static final String GOLD_PATCH_PATH = "/tmp/gold.patch";
    /** One argument of a Linux command line is limited to 128 KiB (the prompt becomes the {@code --prompt} value). */
    public static final int MAX_PROMPT_BYTES = 100_000;

    private Prompts() {
    }

    public static String issue(Instance inst) {
        return inst.problemStatement();
    }

    private static ObjectNode done() {
        return JsonNodeFactory.instance.objectNode().put("text", "done").put("stopReason", "end_turn");
    }

    private static ObjectNode toolUses(ObjectNode... uses) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        ArrayNode a = o.putArray("toolUses");
        for (ObjectNode u : uses) {
            a.add(u);
        }
        return o;
    }

    private static ObjectNode use(String name, ObjectNode input) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("name", name);
        o.set("input", input);
        return o;
    }

    /** The canned responses of a fake mode. Tool calls are separate entries: the calls of one response run concurrently. */
    public static ArrayNode fakeScript(Instance inst, String mode) {
        ArrayNode out = JsonNodeFactory.instance.arrayNode();
        switch (mode) {
            case "noop" -> out.add(done());
            case "gold" -> {
                if (inst.goldPatch().isBlank()) {
                    throw new IllegalArgumentException(inst.instanceId()
                            + ": no gold 'patch' in the instance (fake gold needs the dataset field)");
                }
                out.add(toolUses(use("write_file", JsonNodeFactory.instance.objectNode().put("path", GOLD_PATCH_PATH)
                        .put("content", inst.goldPatch()))));
                out.add(toolUses(use("bash", JsonNodeFactory.instance.objectNode()
                        .put("command", "cd /testbed && git apply " + GOLD_PATCH_PATH))));
                out.add(done());
            }
            case "edits" -> {
                List<JsonNode> edits = inst.fakeEdits();
                if (!edits.isEmpty()) {
                    ObjectNode o = JsonNodeFactory.instance.objectNode();
                    ArrayNode a = o.putArray("toolUses");
                    for (JsonNode e : edits) {
                        a.add(use("write_file", JsonNodeFactory.instance.objectNode().put("path", e.path("path").asText())
                                .put("content", e.path("content").asText())));
                    }
                    out.add(o);
                }
                out.add(done());
            }
            default -> throw new IllegalArgumentException("unknown fake mode '" + mode + "'; one of " + String.join(", ", FAKE_MODES));
        }
        return out;
    }

    public static String fake(Instance inst, String mode) {
        String prompt = "!cannedlist " + PyJson.dumps(fakeScript(inst, mode));
        if (prompt.getBytes(StandardCharsets.UTF_8).length > MAX_PROMPT_BYTES) {
            throw new IllegalArgumentException(inst.instanceId() + ": fake script too large for a command line (" + prompt.length() + " chars)");
        }
        return prompt;
    }
}
