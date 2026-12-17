package org.kendar.llm.eval.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@Tag("unit")
class EvalReportsTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path tmp;

    /** A finished run, as the end of a run leaves it: run report and summary.json. */
    private Path run(String model, String folder, boolean... passes) throws IOException {
        Path run = tmp.resolve(model).resolve(folder);
        Path dir = run.resolve("files").resolve("read").resolve("compaction");
        Files.createDirectories(dir);
        ObjectNode meta = M.createObjectNode();
        meta.put("targetModel", model);
        meta.put("targetType", "remote");
        meta.put("targetName", "box");
        meta.put("judgeType", "anthropic");
        meta.put("judgeModel", "judge");
        meta.put("trials", passes.length);
        meta.put("startTime", "2026-11-17T14:30:00Z");
        meta.putArray("passK").add(1);
        meta.putObject("build").put("commit", "0123456789abcdef");
        Files.writeString(run.resolve("run.json"), M.writeValueAsString(meta));
        ObjectNode doc = M.createObjectNode();
        doc.put("case", "read").put("feature", "files").put("strategy", "compaction").put("tag", "FULL");
        long ok = 0;
        for (boolean b : passes) if (b) ok++;
        doc.put("passRate", (double) ok / passes.length).put("passed", ok == passes.length);
        doc.putObject("passAtK");
        doc.putObject("passPowK");
        ArrayNode trials = doc.putArray("trials");
        for (int i = 0; i < passes.length; i++) {
            trials.addObject().put("trial", i + 1).put("passed", passes[i]).put("millis", 100).putArray("checks");
            ObjectNode tr = M.createObjectNode();
            tr.putArray("events");
            tr.putArray("requests").addObject().put("simple", false).put("millis", 10).putObject("usage")
                    .put("inputTokens", 100).put("outputTokens", 10);
            Files.writeString(dir.resolve("trial-" + (i + 1) + ".json"), M.writeValueAsString(tr));
        }
        Files.writeString(dir.resolve("result.json"), M.writeValueAsString(doc));
        ReportBuilder.build(run, false, null, SecretMask.NONE);
        return run;
    }

    @Test
    void rebuildAllWritesTheSameReportsAgain() throws IOException {
        Path a = run("model-a", "run-20261101-090000", true, false);
        Path b = run("model-b", "run-20261117-143000", true, true);
        new EvalReports(tmp).rebuildSummary(List.of(a, b), SecretMask.NONE);
        String reportMd = Files.readString(a.resolve("report.md"));
        String reportHtml = Files.readString(a.resolve("report.html"));
        String merged = Files.readString(tmp.resolve("summary").resolve("merged.md"));
        Files.delete(a.resolve("report.md"));
        Files.delete(a.resolve("report.html"));
        Files.delete(tmp.resolve("summary").resolve("merged.md"));

        List<Path> written = new EvalReports(tmp).rebuildAll();

        assertEquals(reportMd, Files.readString(a.resolve("report.md")));
        assertEquals(reportHtml, Files.readString(a.resolve("report.html")));
        assertEquals(merged, Files.readString(tmp.resolve("summary").resolve("merged.md")));
        // 2 runs x 2 reports, 3 summary files
        assertEquals(7, written.size(), written.toString());
    }

    @Test
    void latestRunOfEveryModel() throws IOException {
        run("model-a", "run-20261101-090000", true);
        Path newer = run("model-a", "run-20261102-090000", true);
        Path b = run("model-b", "run-20261117-143000", true);
        Files.createDirectories(tmp.resolve("model-c").resolve("run-20261118-000000")); // never finished: no summary

        assertEquals(List.of(newer, b), new EvalReports(tmp).latestRuns());
    }

    @Test
    void anEmptyOrMissingFolderHasNothingToRebuild() {
        EvalReports r = new EvalReports(tmp.resolve("missing"));
        assertEquals(List.of(), r.rebuildAll());
        assertFalse(Files.exists(tmp.resolve("missing")));
    }
}
