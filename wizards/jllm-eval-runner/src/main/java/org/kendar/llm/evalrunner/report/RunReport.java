package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** The {@code report} object of a {@code run.json}: the run header and its rows. */
public record RunReport(RunInfo info, List<TaskRow> rows) {
    static final ObjectMapper JSON = new ObjectMapper();

    public RunReport {
        rows = List.copyOf(rows);
    }

    /** The report of {@code <runDir>/run.json}; empty when the file or its {@code report} object is missing. */
    public static Optional<RunReport> read(Path runDir) {
        Path f = runDir.resolve("run.json");
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        JsonNode root;
        try {
            root = JSON.readTree(f.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("unreadable " + f, e);
        }
        JsonNode r = root == null ? null : root.get("report");
        return r == null || !r.isObject() ? Optional.empty() : Optional.of(parse(r));
    }

    public static RunReport parse(JsonNode r) {
        String model = text(r, "model", "");
        RunInfo info = new RunInfo(text(r, "benchmark", ""), text(r, "run_id", ""), text(r, "date", ""),
                HarnessName.model(model), text(r, "harness", HarnessName.of(model)), text(r, "commit", ""), r.get("params"), text(r, "label", "Passed"),
                r.path("unfinished").asLong(0), r.path("capped").asBoolean(false), r.path("fake").asBoolean(false),
                nullableLong(r.get("duration_s")));
        List<TaskRow> rows = new ArrayList<>();
        for (JsonNode x : r.path("rows")) {
            List<String> over = new ArrayList<>();
            x.path("over_cap").forEach(o -> over.add(PyFmt.str(o)));
            JsonNode passed = x.get("passed");
            rows.add(new TaskRow(text(x, "task_id", ""), passed == null || passed.isNull() ? null : passed.asBoolean(),
                    text(x, "outcome", ""), x.path("turns").asLong(0), x.path("cost_usd").asDouble(0.0),
                    x.path("duration_ms").asLong(0), over, x.hasNonNull("error") ? PyFmt.str(x.get("error")) : null,
                    x.path("trial").asLong(1), x.path("denied").asLong(0), nullableLong(x.get("patch_bytes")),
                    nullableLong(x.get("patch_files")), x.path("tokens_in").asLong(0), x.path("tokens_out").asLong(0),
                    x.path("cache_read").asLong(0), x.path("cache_write").asLong(0), x.path("thinking").asLong(0),
                    x.hasNonNull("thinking_source") ? x.get("thinking_source").asText() : null, x.path("calls").asLong(0),
                    x.path("calls_with_usage").asLong(0), harnessUsage(x.get("harness_usage")),
                    x.hasNonNull("level") ? x.get("level").asText() : null));
        }
        return new RunReport(info, rows);
    }

    private static TaskRow.HarnessUsage harnessUsage(JsonNode u) {
        return u == null || !u.isObject() ? null : new TaskRow.HarnessUsage(u.path("input").asLong(0), u.path("output").asLong(0),
                u.path("thinking").asLong(0), u.path("cache_read").asLong(0), u.path("cache_write").asLong(0));
    }

    private static String text(JsonNode n, String field, String dflt) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? dflt : PyFmt.str(v);
    }

    private static Long nullableLong(JsonNode v) {
        return v == null || v.isNull() ? null : v.asLong();
    }
}
