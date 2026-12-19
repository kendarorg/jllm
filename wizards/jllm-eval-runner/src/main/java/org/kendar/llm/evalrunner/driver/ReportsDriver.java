package org.kendar.llm.evalrunner.driver;

import org.kendar.llm.eval.report.EvalReports;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.report.Reports;
import org.kendar.llm.evalrunner.report.RunCompare;
import org.kendar.llm.evalrunner.report.RunTotal;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The reports, all computed here from the files on disk: {@code summaries} renders the summary.md of every run whose
 * run.json / score.json is newer; {@code pages} rewrites {@code eval/index.md} and the pages under {@code eval/data}
 * from the store; {@code record} adds a finished run to the store (or replaces it from its raw output); {@code total}
 * rewrites a batched run's total file; {@code compare} compares harness-bench runs task by task; {@code jllm-eval}
 * rebuilds the jllm-eval run reports and the cross-model summary.
 */
final class ReportsDriver implements Driver {

    static final String EVAL_RESULTS = "eval/jllm-eval/eval-results";
    private static final Pattern STAMP = Pattern.compile("\\d{8}-\\d{6}(-[a-z]+)?");

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command c, Context context) {
        String action = c.value("action");
        String target = c.value("bench");
        String stamp = c.value("stamp");
        if (List.of("record", "total").contains(action) && !STAMP.matcher(stamp).matches()) {
            throw RunnerException.badRequest("Run: the stamp of the run, yyyyMMdd-HHmmss (see the runs list)");
        }
        List<String> runs = c.list("runs");
        if ("compare".equals(action) && (runs.size() < 2 || runs.stream().anyMatch(r -> !r.matches("[A-Za-z0-9._-]+") || r.startsWith(".")))) {
            throw RunnerException.badRequest("Runs to compare: at least two harness-bench run ids (see the runs list)");
        }
        Reports reports = new Reports(context.results());
        EvalReports eval = new EvalReports(context.workspace().resolve(EVAL_RESULTS));
        String display = switch (action) {
            case "summaries" -> "render the summary.md of every run whose run.json / score.json is newer (eval/results)";
            case "pages" -> "rewrite eval/index.md and the pages under eval/data from the store";
            case "record" -> "record " + target + " " + stamp + " in the store (eval/data)";
            case "total" -> "rewrite the total file of " + target + " " + stamp;
            case "compare" -> "compare the harness-bench runs " + String.join(", ", runs) + " task by task";
            default -> "rebuild the jllm-eval run reports and summary/ of " + EVAL_RESULTS;
        };
        return new Plan(display, Map.of(), job -> {
            switch (action) {
                case "summaries" -> written(job, reports.renderSummaries(context.results(), null));
                case "pages" -> written(job, reports.store().pages());
                case "record" -> job.log(target + " " + stamp + ": " + switch (reports.record(target, stamp, null)) {
                    case RECORDED -> "recorded in eval/data";
                    case ALREADY -> "already recorded; replaced from its raw output";
                    case NOTHING -> "nothing to record";
                });
                case "total" -> {
                    RunTotal.Written total = reports.writeTotal(target, stamp, null);
                    job.log("written: " + total.file() + (total.complete() ? "" : " (some batches have no result yet)"));
                }
                case "compare" -> {
                    try {
                        job.log("written: " + RunCompare.write(context.results().resolve("harness-bench"), runs, Steps.stamp(context.clock())));
                    } catch (IllegalArgumentException e) {
                        job.log("ERROR: " + e.getMessage());
                        return 1;
                    }
                }
                default -> written(job, eval.rebuildAll());
            }
            return 0;
        });
    }

    private static void written(org.kendar.llm.evalrunner.job.JobManager.JobContext job, List<Path> files) {
        files.forEach(f -> job.log("written: " + f));
    }
}
