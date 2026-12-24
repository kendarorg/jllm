package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;
import org.kendar.llm.evalrunner.report.RunInfo;
import org.kendar.llm.evalrunner.report.TaskRow;
import org.kendar.llm.evalrunner.run.ReportJson;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code run.json}: the spec, the run info and the rows of the finished instances, plus the {@code report} object the
 * eval runner renders. Thread-safe.
 */
public final class RunState {

    /** A (trial, instance) pair. */
    public record Key(int trial, String taskId) {
    }

    private final Path path;
    private final RunSpec spec;
    private final ObjectNode info;
    private List<ObjectNode> rows;
    private boolean scored;

    public RunState(Path path, RunSpec spec, ObjectNode info, List<ObjectNode> rows, boolean scored) {
        this.path = path;
        this.spec = spec;
        this.info = info;
        this.rows = new ArrayList<>(rows);
        this.scored = scored;
    }

    public static RunState load(Path runDir) {
        JsonNode d = PyJson.read(runDir.resolve("run.json"));
        List<ObjectNode> rows = new ArrayList<>();
        d.path("rows").forEach(r -> rows.add((ObjectNode) r));
        return new RunState(runDir.resolve("run.json"), RunSpec.fromJson(d.path("spec")), (ObjectNode) d.get("info"), rows,
                d.path("scored").asBoolean(false));
    }

    public RunSpec spec() {
        return spec;
    }

    public Path path() {
        return path;
    }

    public ObjectNode info() {
        return info;
    }

    public synchronized boolean scored() {
        return scored;
    }

    public synchronized void scored(boolean value) {
        scored = value;
    }

    /** A copy of the rows. */
    public synchronized List<ObjectNode> rows() {
        return new ArrayList<>(rows);
    }

    /** Rewrites {@code run.json} (atomic), its {@code report} included. */
    public synchronized void save() {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.set("spec", spec.toJson());
        o.set("info", info);
        o.put("scored", scored);
        ArrayNode a = o.putArray("rows");
        rows.forEach(a::add);
        o.set("report", ReportJson.of(runInfo(), taskRows()));
        PyJson.writeAtomic(path, o);
    }

    public synchronized RunInfo runInfo() {
        return new RunInfo("swe", path.getParent().getFileName().toString(), info.path("date").asText(), SweRunner.modelName(spec), "mini".equals(spec.agent()) ? "mini-swe-agent" : spec.agent(),
                info.path("commit").asText(), info.get("params"), scored ? "Resolved" : "Patch", unfinishedLocked(), spec.capped(),
                spec.fake() != null, null);
    }

    /**
     * A {@code setup_failed} row (Docker, disk, history check) is an infrastructure failure, not a result: a resume runs
     * it again. So is a row whose model API never answered and left no patch: a server outage says nothing about the model.
     */
    public static boolean isFinal(JsonNode row) {
        if ("setup_failed".equals(row.path("outcome").asText())) {
            return false;
        }
        String error = row.hasNonNull("error") ? row.get("error").asText() : "";
        return !(error.contains(SweRunner.API_FAILURE) && row.path("patch_bytes").asLong(0) == 0);
    }

    public synchronized Set<Key> finished() {
        Set<Key> out = new HashSet<>();
        for (ObjectNode r : rows) {
            if (isFinal(r)) {
                out.add(new Key(r.path("trial").asInt(), r.path("task_id").asText()));
            }
        }
        return out;
    }

    public synchronized int unfinished() {
        return unfinishedLocked();
    }

    private int unfinishedLocked() {
        long finals = rows.stream().filter(RunState::isFinal).count();
        return (int) Math.max(0, (long) spec.instanceIds().size() * spec.trials() - finals);
    }

    /** Adds (or replaces) the row of its (trial, instance) and saves. */
    public synchronized void add(ObjectNode row) {
        int trial = row.path("trial").asInt();
        String id = row.path("task_id").asText();
        List<ObjectNode> next = new ArrayList<>();
        for (ObjectNode r : rows) {
            if (!(r.path("trial").asInt() == trial && r.path("task_id").asText().equals(id))) {
                next.add(r);
            }
        }
        next.add(row);
        rows = next;
        save();
    }

    private static TaskRow.HarnessUsage harness(com.fasterxml.jackson.databind.JsonNode u) {
        return u == null || !u.isObject() ? null : new TaskRow.HarnessUsage(u.path("input").asLong(0), u.path("output").asLong(0),
                u.path("thinking").asLong(0), u.path("cache_read").asLong(0), u.path("cache_write").asLong(0));
    }

    synchronized List<TaskRow> taskRows() {
        List<TaskRow> out = new ArrayList<>();
        for (ObjectNode r : rows) {
            Boolean passed = r.hasNonNull("passed") ? r.get("passed").asBoolean() : null;
            if (scored) {
                String resolution = r.hasNonNull("resolution") ? r.get("resolution").asText() : "";
                passed = "resolved".equals(resolution) ? Boolean.TRUE : "unresolved".equals(resolution) ? Boolean.FALSE : null;
            }
            List<String> over = new ArrayList<>();
            r.path("over_cap").forEach(x -> over.add(PyFmt.str(x)));
            out.add(new TaskRow(r.path("task_id").asText(), passed, r.path("outcome").asText(), r.path("turns").asLong(),
                    r.path("cost_usd").asDouble(), r.path("duration_ms").asLong(), over,
                    r.hasNonNull("error") ? PyFmt.str(r.get("error")) : null, r.path("trial").asLong(), r.path("denied").asLong(),
                    r.hasNonNull("patch_bytes") ? r.get("patch_bytes").asLong() : null,
                    r.hasNonNull("patch_files") ? r.get("patch_files").asLong() : null,
                    r.path("tokens_in").asLong(0), r.path("tokens_out").asLong(0), r.path("cache_read").asLong(0),
                    r.path("cache_write").asLong(0), r.path("thinking").asLong(0),
                    r.hasNonNull("thinking_source") ? r.get("thinking_source").asText() : null, r.path("calls").asLong(0),
                    r.path("calls_with_usage").asLong(0), harness(r.get("harness_usage")), null));
        }
        return out;
    }
}
