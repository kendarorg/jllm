package org.kendar.llm.evalrunner.run;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.RunInfo;
import org.kendar.llm.evalrunner.report.TaskRow;

import java.util.Comparator;
import java.util.List;

/** The {@code report} object of a {@code run.json}, as the runners write it (read back by {@code RunReport}). */
public final class ReportJson {

    private ReportJson() {
    }

    /** The run info fields and one row per (task, trial), sorted by task then trial. */
    public static ObjectNode of(RunInfo info, List<TaskRow> rows) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("benchmark", info.benchmark());
        o.put("run_id", info.runId());
        o.put("date", info.date());
        o.put("model", info.model());
        o.put("commit", info.commit());
        o.set("params", info.params().deepCopy());
        o.put("label", info.label());
        o.put("unfinished", info.unfinished());
        o.put("capped", info.capped());
        o.put("fake", info.fake());
        o.put("duration_s", info.durationS());
        ArrayNode out = o.putArray("rows");
        rows.stream().sorted(Comparator.comparing(TaskRow::taskId, PyFmt.CODE_POINT_ORDER).thenComparingLong(TaskRow::trial))
                .forEach(r -> out.add(row(r)));
        return o;
    }

    /** One row of {@code report.rows} (also the raw rows of a harness-bench run.json). */
    public static ObjectNode row(TaskRow r) {
        ObjectNode o = JsonNodeFactory.instance.objectNode();
        o.put("task_id", r.taskId());
        o.put("passed", r.passed());
        o.put("outcome", r.outcome());
        o.put("turns", r.turns());
        o.put("cost_usd", r.costUsd());
        o.put("duration_ms", r.durationMs());
        ArrayNode over = o.putArray("over_cap");
        r.overCap().forEach(over::add);
        o.put("error", r.error());
        o.put("trial", r.trial());
        o.put("denied", r.denied());
        o.put("patch_bytes", r.patchBytes());
        o.put("patch_files", r.patchFiles());
        o.put("tokens_in", r.tokensIn());
        o.put("tokens_out", r.tokensOut());
        o.put("cache_read", r.cacheRead());
        o.put("cache_write", r.cacheWrite());
        return o;
    }
}
