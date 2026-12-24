package org.kendar.llm.evalrunner.driver;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.report.Reports;
import org.kendar.llm.evalrunner.swe.SweCli;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * SWE-bench ({@link SweCli}, in the job's process: the instance containers through the docker CLI; scoring with the
 * official harness), run as harness-bench is: one run per checked box of {@code run}, one after the other, on the same
 * test scenarios: an agent ({@code jllm}, {@code opencode}, {@code mini}: {@code --agent}), {@code reference} (the jllm
 * harness replaying each gold patch: all must resolve) or {@code fake} (the jllm harness answering done: all must fail).
 * The test scenarios are listed here (the first {@code limit}, or the ids); the batches and their resume are
 * {@link BatchPlan}'s (no model or batch size 0: one run). With more than one box each run is {@code <stamp>-<box>}.
 */
final class SweBenchDriver implements Driver {

    static final String BENCH = "swe";
    private static final Map<String, String> NO_MODEL = Map.of("reference", "gold", "fake", "noop");

    /** One checked box: what runs, under which stamp, with which options. */
    record Item(String what, String stamp, boolean single, int trials, List<String> args) {
    }

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command command, Context context) {
        SweCli cli = new SweCli(context.workspace().root());
        Reports reports = new Reports(context.results());
        Path results = context.results().resolve(BENCH);
        if (command.resume()) {
            return BatchPlan.resume(BENCH, SweCli.NAME, cli, reports, results, command.resumeDir(), context);
        }
        List<String> checked = command.list("run");
        if (checked.isEmpty()) {
            throw RunnerException.badRequest("Choose what to run: at least one checkbox");
        }
        int size = command.value("batchSize").isEmpty() ? BatchPlan.DEFAULT_SIZE : command.number("batchSize", BatchPlan.DEFAULT_SIZE);
        List<String> ids = command.list("ids");
        String limit = command.value("limit");
        String dataset = or(command.value("dataset"), Steps.DEFAULT_DATASET);
        String split = or(command.value("split"), Steps.DEFAULT_SPLIT);
        String stamp = Steps.stamp(context.clock());
        Integer tasks = !ids.isEmpty() ? Integer.valueOf(ids.size()) : limit.isEmpty() ? null : Integer.valueOf(command.number("limit", 0));
        List<Item> items = new ArrayList<>();
        for (String what : checked) {
            boolean noModel = NO_MODEL.containsKey(what);
            List<String> args = new ArrayList<>(BatchPlan.withoutSelection(command.args()));
            if (noModel) {
                int t = args.indexOf("--trials");
                if (t >= 0) {
                    args.subList(t, t + 2).clear();
                }
                args.addAll(List.of("--fake", NO_MODEL.get(what)));
            } else {
                args.addAll(0, List.of("--agent", what));
            }
            items.add(new Item(what, checked.size() == 1 ? stamp : stamp + "-" + what, size == 0 || noModel,
                    noModel ? 1 : command.number("trials", 1), List.copyOf(args)));
        }
        List<String> lines = new ArrayList<>();
        lines.add("# the selected test scenarios: " + (!ids.isEmpty() ? String.join(" ", ids)
                : (limit.isEmpty() ? "every one" : "the first " + limit)) + " of " + dataset + " (" + split + ")");
        String model = command.value("provider") + "/" + command.value("model");
        for (Item item : items) {
            lines.add("# " + item.what() + ": " + (item.single() ? "one run:" : "in batches of " + size
                    + " test scenarios (each with its trials), the plan in eval/results/" + BENCH + "/" + item.stamp()
                    + "/run.json; per batch N (resumed once when it fails), then its summary:"));
            lines.add(Steps.show(Steps.cmd(SweCli.NAME, "--run-id", item.single() ? item.stamp() : item.stamp() + "-bNN",
                    "--id", "<id>", "...", item.args())));
            lines.add(CostEstimate.line(results, model, NO_MODEL.containsKey(item.what()) ? "jllm" : item.what(),
                    NO_MODEL.containsKey(item.what()), tasks == null ? null : tasks * item.trials()));
            lines.add(item.single() ? "# then: the summary from run.json"
                    : "# then: eval/results/" + BENCH + "/" + item.stamp() + "-total.md, and the record of the run when every batch is final");
        }
        return new Plan(Steps.lines(lines.toArray(String[]::new)), Map.of(), job -> {
            Map<String, String> docker = Steps.docker(job, context);
            if (docker == null) {
                return 1;
            }
            List<String> selected = !ids.isEmpty() ? ids : Steps.listIds(job, context, dataset, split, limit);
            if (selected.isEmpty()) {
                job.log("ERROR: no test scenario selected");
                return 2;
            }
            int worst = 0;
            for (Item item : items) {
                int exit;
                if (item.single()) {
                    job.log("=== " + item.what() + ": " + selected.size() + " test scenarios, one run " + item.stamp());
                    exit = job.call(cli, BatchPlan.leaf(item.stamp(), selected, item.args()), docker);
                    Steps.renderSummaries(job, reports, results);
                } else {
                    List<BatchPlan.Batch> batches = BatchPlan.plan(item.stamp(), selected, size);
                    BatchPlan.write(results.resolve(item.stamp()), spec(command, dataset, split, item, selected, size), batches,
                            item.trials());
                    job.log("=== " + item.what() + ": " + selected.size() + " test scenarios, " + batches.size() + " batches of " + size);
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

    private static ObjectNode spec(CommandBuilder.Command command, String dataset, String split, Item item, List<String> tasks,
                                   int size) {
        ObjectNode spec = JsonNodeFactory.instance.objectNode();
        spec.put("dataset", dataset);
        spec.put("split", split);
        tasks.forEach(spec.putArray("task_ids")::add);
        spec.put("trials", item.trials());
        spec.put("batch_size", size);
        spec.put("agent", item.what());
        spec.put("provider", command.value("provider"));
        spec.put("model", command.value("model"));
        item.args().forEach(spec.putArray("args")::add);
        return spec;
    }

    private static String or(String value, String otherwise) {
        return value.isEmpty() ? otherwise : value;
    }
}
