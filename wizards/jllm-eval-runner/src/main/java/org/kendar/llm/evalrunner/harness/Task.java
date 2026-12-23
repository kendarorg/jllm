package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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

    /** File types of images, video and sound: a task with one in its input or required output is left out. */
    static final Set<String> MEDIA = Set.of("png", "jpg", "jpeg", "gif", "bmp", "webp", "tif", "tiff", "svg", "ico", "heic",
            "mp3", "wav", "flac", "ogg", "m4a", "aac", "opus", "mp4", "mov", "avi", "mkv", "webm", "m4v", "wmv", "mpg", "mpeg");

    public boolean hook() {
        return truthy(get("hooks_module"));
    }

    public boolean ownDockerfile() {
        return Files.isRegularFile(dir.resolve("environment").resolve("Dockerfile"));
    }

    /** The media file types of the seed workspace and of the required artifacts, sorted. */
    public List<String> media() {
        Set<String> found = new TreeSet<>();
        Path seed = seedDir();
        if (seed != null) {
            try (Stream<Path> files = Files.walk(seed)) {
                files.filter(Files::isRegularFile).map(p -> extension(p.getFileName().toString())).filter(MEDIA::contains)
                        .forEach(found::add);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        requiredArtifacts().stream().map(Task::extension).filter(MEDIA::contains).forEach(found::add);
        return List.copyOf(found);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        return dot > slash ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    /** Why this task is in no level; null when it is in one. */
    public String leftOut() {
        if (get("semantic_judge") != null && !get("semantic_judge").isNull()) {
            return "semantic judge";
        }
        List<String> media = media();
        if (!media.isEmpty()) {
            return "images, video or sound (" + String.join(", ", media) + ")";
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

    /** The level of this task ({@link Levels}); null when it is left out. */
    public String level() {
        if (leftOut() != null) {
            return null;
        }
        if (hook() || ownDockerfile()) {
            return Levels.LEV2;
        }
        return Levels.BASE_DOMAIN.equals(domain) ? Levels.BASE : Levels.LEV1;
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
