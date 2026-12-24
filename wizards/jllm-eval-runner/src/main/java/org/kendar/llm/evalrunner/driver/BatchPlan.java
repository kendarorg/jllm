package org.kendar.llm.evalrunner.driver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.job.JobManager;
import org.kendar.llm.evalrunner.report.Reports;
import org.kendar.llm.evalrunner.report.RunReport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * The batches of a run, the same for every bench: {@code batchSize} tasks each (with all their trials), each its own run
 * {@code <stamp>-bNN}; the plan in {@code <stamp>/run.json}; the batches run one after the other (a failed batch is
 * resumed once, exit 75 stops), the summaries are rendered after each and, at the end, the total and the record. A
 * resume of the plan runs only the batches without a finished report.
 */
final class BatchPlan {

    static final int DEFAULT_SIZE = 5;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** One planned run: its id and its tasks (each with every trial). */
    record Batch(String run, List<String> tasks) {
    }

    private static final java.util.regex.Pattern BATCH = java.util.regex.Pattern.compile("^(.+)-b\\d+$");

    private BatchPlan() {
    }

    /**
     * Resume of a run: a plan ({@code run.json} with {@code batches}) resumes its unfinished batches; one run passes
     * {@code --resume}, then the summaries and, for a batch, the total and record of its run when all its batches are final.
     */
    static Driver.Plan resume(String bench, String name, JobManager.Step cli, Reports reports, Path results, Path runDir,
                              Driver.Context context) {
        String run = runDir.getFileName().toString();
        JsonNode parent = readJson(runDir.resolve("run.json"));
        if (parent != null && parent.path("batches").isArray()) {
            return resume(bench, name, cli, reports, results, run, parent, context);
        }
        List<String> args = List.of("--resume", run);
        java.util.regex.Matcher batch = BATCH.matcher(run);
        String display = Steps.lines(Steps.show(Steps.cmd(name, args)), CostEstimate.resume(results, List.of(run)),
                "# then: summaries from run.json" + (batch.matches() ? "; total and record of " + batch.group(1)
                        + " when all its batches are final" : ""));
        return new Driver.Plan(display, Map.of(), job -> {
            Map<String, String> docker = Steps.docker(job, context);
            if (docker == null) {
                return 1;
            }
            int exit = job.call(cli, args, docker);
            Steps.renderSummaries(job, reports, results);
            if (batch.matches()) {
                Steps.finishRun(job, reports, bench, batch.group(1));
            }
            return exit;
        });
    }

    /** Resume of a batched run: the batches whose run.json has no finished report run (with --resume when started). */
    static Driver.Plan resume(String bench, String name, JobManager.Step cli, Reports reports, Path results, String stamp, JsonNode parent,
                              Driver.Context context) {
        List<Batch> batches = new ArrayList<>();
        for (JsonNode b : parent.path("batches")) {
            LinkedHashSet<String> tasks = new LinkedHashSet<>();
            b.path("units").forEach(u -> tasks.add(u.get(1).asText()));
            batches.add(new Batch(b.path("run").asText(), List.copyOf(tasks)));
        }
        List<String> args = new ArrayList<>();
        parent.path("spec").path("args").forEach(a -> args.add(a.asText()));
        List<Batch> todo = batches.stream().filter(b -> !finished(results.resolve(b.run()))).toList();
        if (args.isEmpty() && todo.stream().anyMatch(b -> !Files.isRegularFile(results.resolve(b.run()).resolve("run.json")))) {
            throw RunnerException.badRequest("The plan of " + stamp + " has no options (spec.args) for its batches not started yet");
        }
        String display = Steps.lines(
                "# resume of " + stamp + ": " + todo.size() + " of " + batches.size() + " batches to run ("
                        + String.join(", ", todo.stream().map(Batch::run).toList()) + "); finished batches are skipped",
                "# per batch: " + Steps.show(Steps.cmd(name, "--resume", stamp + "-bNN"))
                        + " (a batch never started: --run-id " + stamp + "-bNN --id ... " + String.join(" ", args) + ")",
                CostEstimate.resume(results, todo.stream().map(Batch::run).toList()),
                "# then: eval/results/" + bench + "/" + stamp + "-total.md, and the record of the run when every batch is final");
        return new Driver.Plan(display, Map.of(), job -> {
            Map<String, String> docker = Steps.docker(job, context);
            if (docker == null) {
                return 1;
            }
            return run(job, cli, docker, reports, results, bench, stamp, batches, args);
        });
    }

    /** Runs the unfinished batches in turn, then the total and the record of {@code stamp}. */
    static int run(JobManager.JobContext job, JobManager.Step cli, Map<String, String> docker, Reports reports,
                   Path results, String bench, String stamp, List<Batch> batches, List<String> args) throws Exception {
        int fail = 0;
        for (int n = 0; n < batches.size(); n++) {
            Batch b = batches.get(n);
            Path runDir = results.resolve(b.run());
            if (finished(runDir)) {
                job.log("=== batch " + (n + 1) + "/" + batches.size() + " " + b.run() + " finished, skipped");
                continue;
            }
            job.log("=== batch " + (n + 1) + "/" + batches.size() + " " + b.run() + ": " + String.join(" ", b.tasks()));
            List<String> resume = List.of("--resume", b.run());
            int exit = job.call(cli, Files.isRegularFile(runDir.resolve("run.json")) ? resume : leaf(b.run(), b.tasks(), args), docker);
            if (exit != 0 && exit != 75) {
                job.log("WARN: batch " + b.run() + " did not finish (exit " + exit + "), resuming once");
                exit = job.call(cli, resume, docker);
                if (exit != 0 && exit != 75) {
                    fail = 1;
                    job.log("WARN: batch " + b.run() + " failed again: resume " + stamp + " from this page");
                }
            }
            Steps.renderSummaries(job, reports, results);
            if (exit == 75) {
                job.log("Usage limit of the provider: stopped. Resume " + stamp + " from this page when the quota is back.");
                return 75;
            }
        }
        Steps.finishRun(job, reports, bench, stamp);
        return fail;
    }

    /** {@code <stamp>-bNN}: {@code size} tasks each. */
    static List<Batch> plan(String stamp, List<String> tasks, int size) {
        List<List<String>> groups = Steps.batches(tasks, size);
        List<Batch> out = new ArrayList<>();
        for (int n = 0; n < groups.size(); n++) {
            out.add(new Batch(String.format("%s-b%02d", stamp, n + 1), List.copyOf(groups.get(n))));
        }
        return out;
    }

    /** A run whose run.json has a report with nothing unfinished. */
    static boolean finished(Path runDir) {
        try {
            return RunReport.read(runDir).map(r -> r.info().unfinished() == 0).orElse(false);
        } catch (UncheckedIOException e) {
            return false;
        }
    }

    /**
     * {@code <runDir>/run.json}: {@code {"spec": ..., "batches": [{"run", "units": [[trial, task], ...]}]}}, the plan
     * the reports count the batches of.
     */
    static void write(Path runDir, ObjectNode spec, List<Batch> batches, int trials) {
        ObjectNode root = JSON.createObjectNode();
        root.set("spec", spec);
        ArrayNode list = root.putArray("batches");
        for (Batch b : batches) {
            ObjectNode node = list.addObject();
            node.put("run", b.run());
            ArrayNode units = node.putArray("units");
            for (String task : b.tasks()) {
                for (int t = 1; t <= trials; t++) {
                    units.addArray().add(t).add(task);
                }
            }
        }
        try {
            Files.createDirectories(runDir);
            Files.writeString(runDir.resolve("run.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<String> leaf(String runId, List<String> tasks, List<String> args) {
        List<String> run = new ArrayList<>(List.of("--run-id", runId));
        tasks.forEach(id -> run.addAll(List.of("--id", id)));
        run.addAll(args);
        return run;
    }

    /** A JSON file, null when missing or unreadable. */
    static JsonNode readJson(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return JSON.readTree(file.toFile());
        } catch (IOException e) {
            return null;
        }
    }

    /** The options without the selection ({@code --limit}, {@code --id}): each run gets the {@code --id} of its tasks. */
    static List<String> withoutSelection(List<String> args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            if ("--limit".equals(args.get(i)) || "--id".equals(args.get(i))) {
                i++;
            } else {
                out.add(args.get(i));
            }
        }
        return out;
    }
}
