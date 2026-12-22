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
    static final int DEFAULT_BATCH_SIZE = BatchPlan.DEFAULT_SIZE;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The checkboxes that run no model. */
    private static final List<String> NO_MODEL = List.of("reference", "fake");

    /** One checked box: what runs, under which stamp, with which options. */
    record Item(String what, String stamp, boolean single, int trials, List<String> args) {
    }

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command command, Context context) {
        Path repo = context.workspace().root();
        HarnessCli cli = new HarnessCli(repo);
        Reports reports = new Reports(context.results());
        Path results = context.results().resolve(BENCH);

        if (command.resume()) {
            return BatchPlan.resume(BENCH, HarnessCli.NAME, cli, reports, results, command.resumeDir(), context);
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
            List<String> args = new ArrayList<>(BatchPlan.withoutSelection(command.args()));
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
                selected = Catalog.ids(upstream, levels, command.value("domain"), ids, limit.isEmpty() ? null : Integer.valueOf(limit));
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
                    exit = job.call(cli, BatchPlan.leaf(item.stamp(), selected, item.args()), docker);
                    Steps.renderSummaries(job, reports, results);
                } else {
                    List<BatchPlan.Batch> batches = BatchPlan.plan(item.stamp(), selected, size);
                    BatchPlan.write(results.resolve(item.stamp()), spec(command, levels, item, selected, size), batches, item.trials());
                    job.log("=== " + item.what() + ": " + selected.size() + " tasks, " + batches.size() + " batches of " + size);
                    exit = BatchPlan.run(job, cli, docker, reports, results, BENCH, item.stamp(), batches, item.args());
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

}
