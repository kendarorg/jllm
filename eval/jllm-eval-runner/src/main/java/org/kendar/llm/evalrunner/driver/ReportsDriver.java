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
 * run.json / score.json is newer; {@code index} rebuilds {@code eval/index.md}, the per-bench indexes and the jllm-eval
 * history index; {@code record} adds a finished run to {@code eval/results.json} and the indexes (once); {@code total}
 * rewrites a batched run's total file; {@code jllm-eval} rebuilds every jllm-eval report (run reports, recaps, history
 * index, merged summary).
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
            case "index" -> "rebuild eval/index.md, eval/results/<bench>/index.md and " + EVAL_RESULTS + "/history/INDEX.md";
            case "record" -> "record " + target + " " + stamp + " in eval/results.json and the indexes (once)";
            case "total" -> "rewrite the total file of " + target + " " + stamp;
            case "compare" -> "compare the harness-bench runs " + String.join(", ", runs) + " task by task";
            default -> "rebuild the jllm-eval run reports, recaps, history/INDEX.md and summary/ of " + EVAL_RESULTS;
        };
        return new Plan(display, Map.of(), job -> {
            switch (action) {
                case "summaries" -> Steps.renderSummaries(job, reports, context.results());
                case "index" -> {
                    written(job, reports.rebuildIndex());
                    written(job, eval.rebuildIndex());
                }
                case "record" -> job.log(target + " " + stamp + ": " + switch (reports.record(target, stamp)) {
                    case RECORDED -> "recorded in eval/results.json and the indexes";
                    case ALREADY -> "already recorded; indexes rebuilt";
                    case NOTHING -> "nothing to record";
                });
                case "total" -> {
                    RunTotal.Written total = reports.writeTotal(target, stamp);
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
