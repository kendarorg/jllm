package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A task package of the upstream checkout ({@code tasks/<id>/task.yaml} and its files): prompt, seed workspace, grader
 * inputs.
 *
 * @param meta the parsed {@code task.yaml} (an object)
 */
public record Task(String taskId, String title, String domain, String difficulty, Path dir, JsonNode meta) {

    public Task {
        meta = meta == null || !meta.isObject() ? JsonNodeFactory.instance.objectNode() : meta;
    }

    /** A Python truth test of a YAML value. */
    static boolean truthy(JsonNode v) {
        return !(v == null || v.isMissingNode() || v.isNull() || (v.isContainerNode() && v.isEmpty())
                || (v.isNumber() && v.asDouble() == 0) || (v.isTextual() && v.textValue().isEmpty())
                || (v.isBoolean() && !v.booleanValue()));
    }

    /** {@code str(v)} of a YAML value. */
    static String str(JsonNode v) {
        return PyFmt.str(v);
    }

    private JsonNode get(String key) {
        return meta.get(key);
    }

    public int timeoutSec() {
        JsonNode v = get("timeout_sec");
        return truthy(v) ? v.asInt() : 600;
    }

    public List<String> requiredArtifacts() {
        List<String> out = new ArrayList<>();
        JsonNode v = get("required_artifacts");
        if (truthy(v)) {
            v.forEach(x -> out.add(str(x)));
        }
        return out;
    }

    /** The {@code mutation_contract} object (empty when absent). */
    public JsonNode mutationContract() {
        JsonNode v = get("mutation_contract");
        return truthy(v) ? v : JsonNodeFactory.instance.objectNode();
    }

    public List<String> promptFiles() {
        JsonNode names = get("prompt_files");
        List<String> out = new ArrayList<>();
        if (truthy(names)) {
            names.forEach(x -> out.add(str(x)));
            return out;
        }
        JsonNode one = get("prompt_file");
        out.add(truthy(one) ? str(one) : "prompt.txt");
        return out;
    }

    public String outcomeTest() {
        JsonNode v = get("outcome_test");
        return truthy(v) ? str(v) : "";
    }

    /** Why this task cannot run with this runner; null when it can. */
    public String unsupported() {
        if (truthy(get("hooks_module"))) {
            return "hook module (state or services built by the upstream controller)";
        }
        if (Files.isRegularFile(dir.resolve("environment").resolve("Dockerfile"))) {
            return "environment Dockerfile overlay";
        }
        if (get("semantic_judge") != null && !get("semantic_judge").isNull()) {
            return "semantic judge (needs an OpenAI-compatible endpoint with a fixed key)";
        }
        if (truthy(get("oracle_module")) || truthy(get("oracle_spec"))) {
            return "legacy oracle";
        }
        if (promptFiles().size() != 1) {
            return "multi-round prompt";
        }
        if (outcomeTest().strip().isEmpty()) {
            return "no outcome test";
        }
        return null;
    }

    /** The cases file as compact JSON (non-ASCII kept), as the grader reads it from its environment. */
    public String casesJson() throws IOException {
        JsonNode v = get("cases_file");
        String name = truthy(v) ? str(v) : "tests/cases.yaml";
        JsonNode data = Catalog.YAML.readTree(Files.readString(dir.resolve(name), StandardCharsets.UTF_8));
        return PyJson.MAPPER.writeValueAsString(data);
    }

    /** The prompt file with {@code $WORKSPACE} resolved and, when the task declares one, the enforced change contract appended (as upstream renders it). */
    public String prompt() throws IOException {
        String text = text(dir.resolve(promptFiles().get(0))).replace("$WORKSPACE", "/workspace");
        if (!meta.has("mutation_contract")) {
            return text;
        }
        JsonNode c = mutationContract();
        return text.stripTrailing()
                + "\n\n---\n\n## Enforced workspace change contract\n\n"
                + "The controller compares the final state of `/workspace` after every round with that round's starting state. "
                + "At the end of the round, only these final-state differences may remain:\n\n"
                + "- Create: " + paths(c, "allowed_created") + "\n- Modify: " + paths(c, "allowed_modified") + "\n- Delete: "
                + paths(c, "allowed_deleted") + "\n\n"
                + "Do not leave any other created, modified, or deleted path in `/workspace`; do not leave symlinks, special files, "
                + "or undeclared directories there. Put persistent scratch helpers in `/runtime` and single-round temporary files in `/tmp`.\n";
    }

    private static String paths(JsonNode contract, String key) {
        JsonNode items = contract.get(key);
        if (!truthy(items)) {
            return "none";
        }
        List<String> out = new ArrayList<>();
        items.forEach(x -> out.add("`" + str(x) + "`"));
        return out.stream().collect(Collectors.joining(", "));
    }

    /** A text file read as Python's {@code read_text} does (universal newlines). */
    static String text(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n');
    }

    /** The known-good solution shipped with the task, laid over the seed; null when the task has none. */
    public Path referenceDir() {
        Path d = dir.resolve("tests").resolve("reference");
        return Files.isDirectory(d) ? d : null;
    }

    /** The seed workspace folder; null when the task has none. */
    public Path seedDir() {
        JsonNode v = get("workspace_dir");
        Path d = dir.resolve(truthy(v) ? str(v) : "workspace");
        return Files.isDirectory(d) ? d : null;
    }
}
