package org.kendar.llm.evalrunner.driver;

import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.report.Reports;
import org.kendar.llm.evalrunner.swe.SweCli;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SWE-bench with the jllm harness ({@link SweCli}, in the job's process: containers through the docker CLI; scoring with
 * the official harness, the only Python). Built for small machines: the instances run in batches (default: the
 * workers, 5 without workers), each batch its own run {@code <stamp>-bNN}, scored and pruned before the next starts, so
 * the Docker disk holds one batch of instance images. A batch that fails is resumed once. The runner renders the
 * summaries from run.json after each step and, when the run is done, writes {@code <stamp>-total.md} and records the
 * run. Fake runs, instance ids, a resume and batch size 0 run as one single run.
 */
final class SweJllmDriver implements Driver {

    static final String BENCH = "swe";
    private static final Pattern BATCH = Pattern.compile("^(\\d{8}-\\d{6})-b\\d+$");

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command command, Context context) {
        SweCli swe = new SweCli(context.workspace().root());
        Reports reports = new Reports(context.results());
        Path results = context.results().resolve(BENCH);
        int workers = command.number("workers", 0);
        int size = command.value("batchSize").isEmpty() ? (workers > 0 ? workers : 5) : command.number("batchSize", 5);
        boolean single = command.resume() || !command.value("fake").isEmpty() || !command.list("ids").isEmpty() || size == 0;
        String estimate = estimate(command, results);

        if (single) {
            // every instance of the dataset as one run: the ids are listed here, jllm-swe gets them as --id
            boolean all = !command.resume() && command.list("ids").isEmpty() && command.value("limit").isEmpty();
            List<String> args = command.args();
            Matcher batch = BATCH.matcher(command.value("resume"));
            String display = Steps.lines(all ? "# with --id of every instance of the dataset" : "",
                    Steps.show(Steps.cmd(SweCli.NAME, args)), estimate, "# then: summaries from run.json"
                    + (batch.matches() ? "; total and record of " + batch.group(1) + " when all its batches are final" : ""));
            return new Plan(display, Map.of(), job -> {
                Map<String, String> docker = Steps.docker(job, context);
                if (docker == null) {
                    return 1;
                }
                List<String> withIds = new ArrayList<>(args);
                if (all) {
                    Steps.listIds(job, context, or(command.value("dataset"), Steps.DEFAULT_DATASET),
                            or(command.value("split"), Steps.DEFAULT_SPLIT), "").forEach(id -> withIds.addAll(List.of("--id", id)));
                }
                int exit = job.call(swe, withIds, docker);
                Steps.renderSummaries(job, reports, results);
                if (batch.matches()) {
                    Steps.finishRun(job, reports, BENCH, batch.group(1));
                }
                return exit;
            });
        }

        // batches: the limit picks the first N ids here, jllm-swe gets the ids of one batch
        List<String> pass = withoutLimit(command.args());
        String dataset = or(command.value("dataset"), Steps.DEFAULT_DATASET);
        String split = or(command.value("split"), Steps.DEFAULT_SPLIT);
        String limit = command.value("limit");
        String stamp = Steps.stamp(context.clock());
        String display = Steps.lines(
                "# instances of " + dataset + " (" + split + ")" + (limit.isEmpty() ? "" : ", the first " + limit)
                        + ", in batches of " + size,
                "# per batch N (resumed once when it fails), then its summary:",
                Steps.show(Steps.cmd(SweCli.NAME, "--run-id", stamp + "-bNN", "--id", "<id>", "...", pass)),
                estimate,
                "# then: eval/results/swe/" + stamp + "-total.md, and the record of the run when every batch is final");
        return new Plan(display, Map.of(), job -> {
            Map<String, String> docker = Steps.docker(job, context);
            if (docker == null) {
                return 1;
            }
            List<String> ids = Steps.listIds(job, context, dataset, split, limit);
            List<List<String>> batches = Steps.batches(ids, size);
            job.log(ids.size() + " instances, " + batches.size() + " batches of " + size);
            int fail = 0;
            for (int n = 0; n < batches.size(); n++) {
                String runId = String.format("%s-b%02d", stamp, n + 1);
                job.log("=== batch " + (n + 1) + "/" + batches.size() + ": " + String.join(" ", batches.get(n)));
                List<String> run = new ArrayList<>(List.of("--run-id", runId));
                batches.get(n).forEach(id -> run.addAll(List.of("--id", id)));
                run.addAll(pass);
                int exit = job.call(swe, run, docker);
                if (exit == 75) {
                    Steps.renderSummaries(job, reports, results);
                    job.log("Usage limit of the provider: stopped. Resume " + runId + " from this page when the quota is back,"
                            + " then start the remaining instances.");
                    return 75;
                }
                if (exit != 0 && !java.nio.file.Files.isDirectory(results.resolve(runId))) {
                    job.log("ERROR: batch " + runId + " was refused before it started (exit " + exit + "): fix the settings above,"
                            + " nothing to resume");
                    return 1;
                }
                if (exit != 0) {
                    job.log("WARN: batch " + runId + " did not finish (exit " + exit + "), resuming once");
                    exit = job.call(swe, List.of("--resume", runId), docker);
                    if (exit != 0) {
                        fail = 1;
                        job.log("WARN: batch " + runId + " failed again: resume it from this page");
                    }
                }
                Steps.renderSummaries(job, reports, results);
            }
            Steps.finishRun(job, reports, BENCH, stamp);
            return fail;
        });
    }

    /** The cost line of the plan: a resume prices what is unfinished, a new run its instances x trials (all: per instance). */
    static String estimate(CommandBuilder.Command command, Path results) {
        if (command.resume()) {
            return CostEstimate.resume(results, List.of(command.resumeDir().getFileName().toString()));
        }
        String fake = command.value("fake");
        String model = fake.isEmpty() ? (or(command.value("provider"), "default") + "/" + command.value("model")).replaceAll("/+$", "")
                : "fake/" + fake;
        Integer instances = !command.list("ids").isEmpty() ? Integer.valueOf(command.list("ids").size())
                : command.value("limit").isEmpty() ? null : Integer.valueOf(command.number("limit", 0));
        int trials = fake.isEmpty() ? command.number("trials", 1) : 1;
        return CostEstimate.line(results, model, "jllm", !fake.isEmpty(), instances == null ? null : instances * trials);
    }

    static List<String> withoutLimit(List<String> args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            if ("--limit".equals(args.get(i))) {
                i++;
            } else {
                out.add(args.get(i));
            }
        }
        return out;
    }

    static String or(String value, String otherwise) {
        return value.isEmpty() ? otherwise : value;
    }
}
