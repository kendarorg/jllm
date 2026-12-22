package org.kendar.llm.evalrunner.driver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.harness.Catalog;
import org.kendar.llm.evalrunner.harness.HarnessCli;
import org.kendar.llm.evalrunner.harness.Levels;
import org.kendar.llm.evalrunner.harness.Upstream;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * harness-bench ({@link HarnessCli}, in the job's process: the task and grader containers through the docker CLI,
 * {@code run.json} with the raw results). The selected task ids come from the catalog of the upstream checkout
 * ({@link Catalog}, cloned at the pinned commit when missing): the tasks of the checked levels ({@link Levels}) joined
 * into one list sorted by id; the runner plans the batches of {@code batchSize} tasks
 * (default 5, with all their trials; 0 or a fake model: one run), each its own run {@code <stamp>-bNN}, writes the plan
 * to {@code <stamp>/run.json}, runs the batches one after the other (a failed batch is resumed once, exit 75 stops),
 * renders the summaries after each and, at the end, the total and the record. A resume of the plan runs only the
 * batches without a finished report; a resume of one run passes {@code --resume}.
 */
final class HarnessBenchDriver implements Driver {

    static final String BENCH = "harness-bench";
    static final int DEFAULT_BATCH_SIZE = 5;
    private static final Pattern BATCH = Pattern.compile("^(.+)-b\\d+$");
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Options of the selection: listed here, then replaced by the --id of each run. */
    private static final List<String> SELECTION = List.of("--limit", "--id");

    /** The checkboxes that run no model. */
    private static final List<String> NO_MODEL = List.of("reference", "fake");

    /** One checked box: what runs, under which stamp, with which options. */
    record Item(String what, String stamp, boolean single, int trials, List<String> args) {
    }

    /** One planned run: its id and its tasks (each with every trial). */
    record Batch(String run, List<String> tasks) {
    }

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command command, Context context) {
        Path repo = context.workspace().root();
        HarnessCli cli = new HarnessCli(repo);
        Reports reports = new Reports(context.results());
        Path results = context.results().resolve(BENCH);

        if (command.resume()) {
            String name = command.resumeDir().getFileName().toString();
            JsonNode parent = readJson(command.resumeDir().resolve("run.json"));
            if (parent != null && parent.path("batches").isArray()) {
                return resumePlan(cli, reports, results, name, parent, context);
            }
            List<String> run = List.of("--resume", name);
            Matcher batch = BATCH.matcher(name);
            String display = Steps.lines(Steps.show(Steps.cmd(HarnessCli.NAME, run)),
                    CostEstimate.resume(results, List.of(name)),
                    "# then: summaries from run.json" + (batch.matches() ? "; total and record of " + batch.group(1)
                            + " when all its batches are final" : ""));
            return new Plan(display, Map.of(), job -> {
                Map<String, String> docker = Steps.docker(job, context);
                if (docker == null) {
                    return 1;
                }
                int exit = job.call(cli, run, docker);
                Steps.renderSummaries(job, reports, results);
                if (batch.matches()) {
                    Steps.finishRun(job, reports, BENCH, batch.group(1));
                }
                return exit;
            });
        }

        List<String> checked = command.list("run");
        if (checked.isEmpty()) {
            throw RunnerException.badRequest("Choose what to run: at least one checkbox");
        }
        int size = command.value("batchSize").isEmpty() ? DEFAULT_BATCH_SIZE : command.number("batchSize", DEFAULT_BATCH_SIZE);
        if (size < 0) {
            throw RunnerException.badRequest("Batch size: 0 or more");
        }
        List<String> levels;
        try {
            levels = Levels.of(command.list("levels"));
        } catch (IllegalArgumentException e) {
            throw RunnerException.badRequest("Levels: " + e.getMessage());
        }
        List<String> ids = command.list("ids");
        String limit = command.value("limit");
        String stamp = Steps.stamp(context.clock());
        Integer tasks = !ids.isEmpty() ? Integer.valueOf(ids.size()) : limit.isEmpty() ? null : Integer.valueOf(command.number("limit", 0));
        List<Item> items = new ArrayList<>();
        for (String what : checked) {
            boolean noModel = NO_MODEL.contains(what);
            List<String> args = new ArrayList<>(withoutSelection(command.args()));
            levels.forEach(l -> args.addAll(List.of("--level", l)));
            if (noModel) {
                int t = args.indexOf("--trials");
                if (t >= 0) {
                    args.subList(t, t + 2).clear();
                }
                args.add("--" + what);
            } else {
                args.addAll(0, List.of("--agent", what));
            }
            items.add(new Item(what, checked.size() == 1 ? stamp : stamp + "-" + what, size == 0 || noModel,
                    noModel ? 1 : command.number("trials", 1), List.copyOf(args)));
        }
        List<String> lines = new ArrayList<>();
        lines.add("# the selected tasks: " + selectionText(levels, ids, limit) + " (catalog of " + Upstream.CHECKOUT + ")");
        String model = command.value("provider") + "/" + command.value("model");
        for (Item item : items) {
            lines.add("# " + item.what() + ": " + (item.single() ? "one run:" : "in batches of " + size
                    + " tasks (each with its trials), the plan in eval/results/" + BENCH + "/" + item.stamp()
                    + "/run.json; per batch N (resumed once when it fails), then its summary:"));
            lines.add(Steps.show(Steps.cmd(HarnessCli.NAME, "--run-id", item.single() ? item.stamp() : item.stamp() + "-bNN",
                    "--id", "<id>", "...", item.args())));
            lines.add(CostEstimate.line(results, model, item.what(), NO_MODEL.contains(item.what()),
                    tasks == null ? null : tasks * item.trials()));
            lines.add(item.single() ? "# then: the summary from run.json"
                    : "# then: eval/results/" + BENCH + "/" + item.stamp() + "-total.md, and the record of the run when every batch is final");
        }
        String display = Steps.lines(lines.toArray(String[]::new));
        return new Plan(display, Map.of(), job -> {
            Map<String, String> docker = Steps.docker(job, context);
            if (docker == null) {
                return 1;
            }
            List<String> selected;
            try {
                Path upstream = Upstream.ensure(repo, job.env(), job::log);
                selected = Catalog.ids(upstream, levels, ids, limit.isEmpty() ? null : Integer.valueOf(limit));
            } catch (IOException | IllegalArgumentException e) {
                job.log("ERROR: " + e.getMessage());
                return 2;
            }
            if (selected.isEmpty()) {
                job.log("ERROR: no task selected");
                return 2;
            }
            int worst = 0;
            for (Item item : items) {
                int exit;
                if (item.single()) {
                    job.log("=== " + item.what() + ": " + selected.size() + " tasks, one run " + item.stamp());
                    exit = job.call(cli, leaf(item.stamp(), selected, item.args()), docker);
                    Steps.renderSummaries(job, reports, results);
                } else {
                    List<Batch> batches = planBatches(item.stamp(), selected, size);
                    writePlan(results.resolve(item.stamp()), spec(command, levels, item, selected, size), batches, item.trials());
                    job.log("=== " + item.what() + ": " + selected.size() + " tasks, " + batches.size() + " batches of " + size);
                    exit = runBatches(job, cli, docker, reports, results, item.stamp(), batches, item.args());
                }
                if (exit == 75 || exit == 130) {
                    return exit;
                }
                if (worst == 0) {
                    worst = exit;
                }
            }
            return worst;
        });
    }

    private static String selectionText(List<String> levels, List<String> ids, String limit) {
        String l = "level" + (levels.size() > 1 ? "s " : " ") + Levels.label(levels);
        if (!ids.isEmpty()) {
            return String.join(" ", ids) + " (" + l + ")";
        }
        return (limit.isEmpty() ? "every task" : "the first " + limit + " tasks, sorted by id,") + " of " + l;
    }

    /** Resume of a batched run: the batches whose run.json has no finished report run (with --resume when started). */
    private Plan resumePlan(HarnessCli cli, Reports reports, Path results, String stamp, JsonNode parent, Context context) {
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
                "# per batch: " + Steps.show(Steps.cmd(HarnessCli.NAME, "--resume", stamp + "-bNN"))
                        + " (a batch never started: --run-id " + stamp + "-bNN --id ... " + String.join(" ", args) + ")",
                CostEstimate.resume(results, todo.stream().map(Batch::run).toList()),
                "# then: eval/results/" + BENCH + "/" + stamp + "-total.md, and the record of the run when every batch is final");
        return new Plan(display, Map.of(), job -> {
            Map<String, String> docker = Steps.docker(job, context);
            if (docker == null) {
                return 1;
            }
            return runBatches(job, cli, docker, reports, results, stamp, batches, args);
        });
    }

    /** Runs the unfinished batches in turn, then the total and the record of {@code stamp}. */
    static int runBatches(JobManager.JobContext job, JobManager.Step cli, Map<String, String> docker, Reports reports,
                          Path results, String stamp, List<Batch> batches, List<String> args) throws Exception {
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
        Steps.finishRun(job, reports, BENCH, stamp);
        return fail;
    }

    /** {@code <stamp>-bNN}: {@code size} tasks each. */
    static List<Batch> planBatches(String stamp, List<String> tasks, int size) {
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
    static void writePlan(Path runDir, ObjectNode spec, List<Batch> batches, int trials) {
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

    private static ObjectNode spec(CommandBuilder.Command command, List<String> levels, Item item, List<String> tasks, int size) {
        ObjectNode spec = JSON.createObjectNode();
        levels.forEach(spec.putArray("levels")::add);
        tasks.forEach(spec.putArray("task_ids")::add);
        spec.put("trials", item.trials());
        spec.put("batch_size", size);
        spec.put("agent", item.what());
        spec.put("provider", command.value("provider"));
        spec.put("model", command.value("model"));
        item.args().forEach(spec.putArray("args")::add);
        return spec;
    }

    private static List<String> leaf(String runId, List<String> tasks, List<String> args) {
        List<String> run = new ArrayList<>(List.of("--run-id", runId));
        tasks.forEach(id -> run.addAll(List.of("--id", id)));
        run.addAll(args);
        return run;
    }

    static List<String> withoutSelection(List<String> args) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            if (SELECTION.contains(args.get(i))) {
                i++;
            } else {
                out.add(args.get(i));
            }
        }
        return out;
    }

    private static JsonNode readJson(Path file) {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return JSON.readTree(file.toFile());
        } catch (IOException e) {
            return null;
        }
    }
}
