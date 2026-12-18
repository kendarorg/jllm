package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A SWE-bench instance (official field names).
 *
 * @param repo owner/name
 * @param raw  the whole dataset row
 */
public record Instance(String instanceId, String repo, String baseCommit, String problemStatement, ObjectNode raw) {

    public static Instance of(JsonNode row) {
        for (String f : List.of("instance_id", "repo", "base_commit", "problem_statement")) {
            if (!row.hasNonNull(f)) {
                throw new IllegalArgumentException("KeyError('" + f + "')");
            }
        }
        return new Instance(PyFmt.str(row.get("instance_id")), PyFmt.str(row.get("repo")), PyFmt.str(row.get("base_commit")),
                PyFmt.str(row.get("problem_statement")), (ObjectNode) row);
    }

    /** The reference fix (dataset field {@code patch}); only used by fake gold, never shown to the agent. */
    public String goldPatch() {
        JsonNode p = raw.get("patch");
        return p == null || p.isNull() ? "" : PyFmt.str(p);
    }

    /** Fake-provider scenario: files to write {@code [{path, content}]}; only used by fake edits. */
    public List<JsonNode> fakeEdits() {
        List<JsonNode> out = new ArrayList<>();
        raw.path("fake_edits").forEach(out::add);
        return out;
    }

    /** The instances of a JSONL file, only {@code ids} when given, the first {@code limit} when not null. */
    public static List<Instance> load(Path path, List<String> ids, Integer limit) throws IOException {
        List<Instance> out = new ArrayList<>();
        List<String> lines = PyFmt.splitLines(Files.readString(path, StandardCharsets.UTF_8));
        for (int n = 0; n < lines.size(); n++) {
            String line = lines.get(n);
            if (line.isBlank()) {
                continue;
            }
            Instance inst;
            try {
                JsonNode d = PyJson.MAPPER.readTree(line);
                if (!d.isObject()) {
                    throw new IllegalArgumentException("not an object");
                }
                inst = of(d);
            } catch (IOException | IllegalArgumentException e) {
                throw new IllegalArgumentException(path + ":" + (n + 1) + ": bad instance (" + e.getMessage() + ")");
            }
            if (ids != null && !ids.isEmpty() && !ids.contains(inst.instanceId())) {
                continue;
            }
            out.add(inst);
        }
        return limit != null && limit < out.size() ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /** One JSON line per row, as {@code json.dumps}. */
    public static void write(List<Instance> instances, Path out) throws IOException {
        Files.createDirectories(out.getParent());
        StringBuilder b = new StringBuilder();
        for (Instance i : instances) {
            b.append(PyJson.dumps(i.raw())).append('\n');
        }
        Files.writeString(out, b.toString(), StandardCharsets.UTF_8);
    }
}
