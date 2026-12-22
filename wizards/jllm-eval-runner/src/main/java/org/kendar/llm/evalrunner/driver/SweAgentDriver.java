package org.kendar.llm.evalrunner.driver;

import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.job.JobManager;
import org.kendar.llm.evalrunner.report.MiniScore;
import org.kendar.llm.evalrunner.report.Reports;
import org.kendar.llm.evalrunner.swe.OpenCode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reference agents on the same SWE-bench instances as the jllm run, scored by the same official harness: mini-SWE-agent
 * ({@code mini}) or opencode ({@code opencode}). Runs in batches (default: the workers): agent, scoring, image pruning
 * per batch. mini-SWE-agent ({@code uv tool run}) and the official harness are Python; opencode runs from the job's
 * process ({@link OpenCode}); predictions, scores, tokens, summaries, the total and the record of the run are written here. A failed step is retried once; a batch folder with a summary.md is skipped,
 * so a resume continues where the run stopped.
 */
final class SweAgentDriver implements Driver {

    private final String agent;

    SweAgentDriver(String agent) {
        this.agent = agent;
    }

    @Override
    public Plan plan(Bench bench, CommandBuilder.Command c, Context context) {
        String uv = Steps.tool("uv", context.env());
        String docker = Steps.tool("docker", context.env());
        Path dir = context.workspace().resolve(bench.workdir());
        String model = c.value("model");
        boolean mini = "mini".equals(agent);
        String agentName = mini ? "mini-SWE-agent" : "opencode";
        if (mini && model.startsWith("anthropic/") && isBlank(context.env().get("ANTHROPIC_API_KEY"))) {
            throw new RunnerException(409, "missing_key", "ANTHROPIC_API_KEY is not set: set it on the Environment page");
        }
        Path out = c.resumeDir() != null ? c.resumeDir() : context.results().resolve(agent).resolve(Steps.stamp(context.clock()));
        String stamp = out.getFileName().toString();
        String dataset = SweJllmDriver.or(c.value("dataset"), Steps.DEFAULT_DATASET);
        String split = SweJllmDriver.or(c.value("split"), Steps.DEFAULT_SPLIT);
        String limit = c.value("limit");
        int workers = c.number("workers", 2);
        int size = c.number("batchSize", 0) > 0 ? c.number("batchSize", 0) : workers;
        boolean score = c.on("score");
        boolean prune = c.on("prune");
        int scoreWorkers = c.number("scoreWorkers", 1);
        MiniScore scorer = new MiniScore(context.workspace().root());
        OpenCode openCode = new OpenCode(context.workspace().root());
        Reports reports = new Reports(context.results());
        Map<String, String> env = new HashMap<>();
        if (mini) {
            env.put("MSWEA_COST_TRACKING", "ignore_errors");
            env.put("MSWEA_SILENT_STARTUP", "1");
        }

        String display = Steps.lines(
                "# out: " + context.workspace().relative(out) + (c.resume() ? " (resume: batches with a summary.md are skipped)" : ""),
                "# instances of " + dataset + " (" + split + ")" + (limit.isEmpty() ? "" : ", the first " + limit)
                        + ", in batches of " + size,
                "# per batch (each step retried once):",
                Steps.show(agentCommand(uv, c, out.resolve("batch-NN"), List.of("<ids>"), dataset, split, workers)),
                score ? "# predictions.jsonl, then: " + Steps.show(scorer.harnessCommand(out.resolve("batch-NN").resolve("predictions.jsonl"),
                        out.getFileName() + "-batch-NN", uv, dataset, split, scoreWorkers, List.of("<ids>")).command()) : "",
                score ? "# then: score.json and summary.md of the batch" : "",
                prune ? "# then: docker rmi of the instance images" : "",
                score ? "# at the end: " + context.workspace().relative(out) + "/total.md, and the record of the run when final" : "");

        return new Plan(display, env, job -> {
            Files.createDirectories(out);
            Map<String, String> dockerEnv = Steps.docker(job, context);
            if (dockerEnv == null) {
                return 1;
            }
            Map<String, String> stepEnv = new HashMap<>(env);
            stepEnv.putAll(dockerEnv);
            if (mini) {
                Files.writeString(out.resolve("overrides.yaml"), "agent:\n  step_limit: " + c.number("maxTurns", 150)
                        + "\n  cost_limit: 0\nenvironment:\n  run_args: [\"--rm\", \"--memory=" + or(c, "memory", "2g")
                        + "\", \"--cpus=" + or(c, "cpus", "2") + "\"]\n", StandardCharsets.UTF_8);
            }
            List<String> ids = Steps.listIds(job, context, dataset, split, limit);
            List<List<String>> batches = Steps.batches(ids, size);
            job.log(agent + ": model=" + model + " dataset=" + dataset + " " + ids.size() + " instances, batches of "
                    + size + ", workers=" + workers + " out=" + out);
            int fail = 0;
            for (int n = 0; n < batches.size(); n++) {
                Path batch = out.resolve(String.format("batch-%02d", n + 1));
                if (Files.isRegularFile(batch.resolve("summary.md"))) {
                    job.log("=== " + batch.getFileName() + " done, skipped");
                    continue;
                }
                job.log("=== " + batch.getFileName() + ": " + String.join(" ", batches.get(n)));
                Files.createDirectories(batch);
                // instances already done in the batch folder are skipped by the agent runner itself
                List<String> batchIds = batches.get(n);
                int exit = mini
                        ? Steps.withRetry(job, batch.getFileName() + " agent phase",
                        agentCommand(uv, c, batch, batchIds, dataset, split, workers), dir, stepEnv)
                        : Steps.withRetry(job, batch.getFileName() + " agent phase",
                        () -> job.call(openCode, openCodeArgs(c, batch, batchIds, dataset, split, workers), stepEnv));
                if (exit == 75) {
                    job.log("Usage limit of the provider: stopped. Resume this run from this page when the quota is back.");
                    return 75;
                }
                if (exit != 0) {
                    fail = 1;
                    job.log("WARN: " + batch.getFileName() + " agent phase failed again (resume the run from this page)");
                }
                if (!Files.isRegularFile(batch.resolve("preds.json"))) {
                    fail = 1;
                    job.log("ERROR: " + batch.resolve("preds.json") + " missing (no instance finished)");
                    continue;
                }
                if (score && !score(job, scorer, uv, batch, model, agentName, dataset, split, scoreWorkers, stepEnv)) {
                    fail = 1;
                    job.log("WARN: " + batch.getFileName() + " scoring failed again (resume the run from this page)");
                }
                if (prune) {
                    for (List<String> rmi : MiniScore.pruneCommands(batch, docker)) {
                        job.exec(rmi, dir, stepEnv); // an image in use stays
                    }
                }
            }
            if (score) {
                Steps.finishRun(job, reports, agent, stamp);
            }
            return fail;
        });
    }

    /** predictions.jsonl, the official harness (retried once), then score.json and summary.md. */
    private static boolean score(JobManager.JobContext job, MiniScore scorer, String uv, Path batch, String model,
                                 String agentName, String dataset, String split, int workers,
                                 Map<String, String> stepEnv) throws Exception {
        List<String> ids = scorer.writePredictions(batch, model);
        MiniScore.HarnessCall call = scorer.harnessCommand(batch.resolve("predictions.jsonl"), MiniScore.runId(batch), uv, dataset,
                split, workers, ids);
        Map<String, String> env = new HashMap<>(stepEnv);
        env.putAll(call.env());
        int exit = Steps.withRetry(job, batch.getFileName() + " scoring", call.command(), call.cwd(), env);
        if (exit != 0) {
            return false;
        }
        if (MiniScore.writeScore(batch, agentName, model, dataset, split).isEmpty()) {
            job.log("ERROR: no harness report in " + batch);
            return false;
        }
        job.log("summary: " + batch.resolve("summary.md"));
        return true;
    }

    /** The agent phase of a batch as text for the plan. */
    private List<String> agentCommand(String uv, CommandBuilder.Command c, Path batch, List<String> ids, String dataset,
                                      String split, int workers) {
        if ("mini".equals(agent)) {
            String filter = "^(" + String.join("|", ids) + ")$";
            return Steps.cmd(uv, "tool", "run", "--from", "mini-swe-agent", "mini-extra", "swebench", "--subset", dataset,
                    "--split", split, "--filter", filter, "-c", "swebench.yaml", "-c",
                    batch.getParent().resolve("overrides.yaml").toString(), "-m", c.value("model"), "-w", workers,
                    "-o", batch.toString());
        }
        return Steps.cmd(OpenCode.NAME, openCodeArgs(c, batch, ids, dataset, split, workers));
    }

    private static List<String> openCodeArgs(CommandBuilder.Command c, Path batch, List<String> ids, String dataset, String split,
                                             int workers) {
        List<String> command = new java.util.ArrayList<>(List.of("--out", batch.toString()));
        ids.forEach(id -> command.addAll(List.of("--id", id)));
        command.addAll(List.of("--dataset", dataset, "--split", split, "--model", c.value("model"),
                "--base-url", c.value("baseUrl"), "--workers", String.valueOf(workers),
                "--timeout", or(c, "timeout", "7200"), "--memory", or(c, "memory", "4g"), "--cpus", or(c, "cpus", "2"),
                "--network", or(c, "network", "bridge"), "--context", or(c, "context", "131072"),
                "--max-output", or(c, "maxOutput", "16384"), "--version", or(c, "opencodeVersion", "latest/download"),
                "--max-turns", String.valueOf(c.number("maxTurns", 150))));
        return command;
    }

    private static String or(CommandBuilder.Command c, String key, String otherwise) {
        return SweJllmDriver.or(c.value(key), otherwise);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
