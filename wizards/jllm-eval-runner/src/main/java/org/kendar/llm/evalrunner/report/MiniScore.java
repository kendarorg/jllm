package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Scoring of a mini-SWE-agent / opencode batch folder ({@code <results>/{mini,opencode}/<stamp>/batch-NN}) with the
 * official SWE-bench harness, in three steps the caller runs in turn:
 * <ol>
 *     <li>{@link #writePredictions}: {@code preds.json} to {@code predictions.jsonl};</li>
 *     <li>{@link #harnessCommand}: the harness process to run (command, environment overlay, working folder);</li>
 *     <li>{@link #writeScore}: reads the harness report, writes {@code score.json} and {@code summary.md}.</li>
 * </ol>
 * {@link #pruneCommands} gives the {@code docker rmi} commands of the instance images (failures, e.g. an image in use,
 * are to be ignored).
 */
public final class MiniScore {
    public static final String HARNESS_MODULE = "swebench.harness.run_evaluation";
    private static final List<String> TOKEN_KEYS = List.of("input", "output", "cache_read", "cache_creation");

    /**
     * The harness process.
     *
     * @param env variables to set over the current environment
     */
    public record HarnessCall(List<String> command, Map<String, String> env, Path cwd) {
    }

    private final Path repo;
    private final boolean windows;

    /** {@code repo}: the repository root (holding {@code eval/jllm-swe}). */
    public MiniScore(Path repo) {
        this(repo, System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
    }

    MiniScore(Path repo, boolean windows) {
        this.repo = repo;
        this.windows = windows;
    }

    /** The harness run id of a batch folder: {@code <stamp>-<batch-NN>} (the harness names its images and logs after it). */
    public static String runId(Path batch) {
        Path abs = batch.toAbsolutePath().normalize();
        return abs.getParent().getFileName() + "-" + abs.getFileName();
    }

    /** The prebuilt instance image, as swebench names it. */
    public static String imageKey(String instanceId) {
        return ("swebench/sweb.eval.x86_64." + instanceId.toLowerCase(Locale.ROOT) + ":latest").replace("__", "_1776_");
    }

    /** {@code instance_id -> model_patch} of {@code <batch>/preds.json}, in file order. */
    public static Map<String, String> predictions(Path batch) {
        Path f = batch.resolve("preds.json");
        if (!Files.isRegularFile(f)) {
            throw new IllegalStateException(f + " missing (no instance finished)");
        }
        JsonNode preds = readJson(f);
        Map<String, String> out = new LinkedHashMap<>();
        preds.fields().forEachRemaining(e -> {
            JsonNode p = e.getValue().get("model_patch");
            out.put(e.getKey(), p == null || p.isNull() ? "" : PyFmt.str(p));
        });
        return out;
    }

    /** Writes {@code <batch>/predictions.jsonl} from {@code preds.json}; returns the instance ids. */
    public List<String> writePredictions(Path batch, String model) {
        Map<String, String> preds = predictions(batch);
        List<String> lines = new ArrayList<>();
        preds.forEach((id, patch) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("instance_id", id);
            r.put("model_name_or_path", model);
            r.put("model_patch", patch);
            lines.add(PyFmt.json(r, false));
        });
        PyFmt.writeText(batch.resolve("predictions.jsonl"), String.join("\n", lines) + "\n");
        return new ArrayList<>(preds.keySet());
    }

    /**
     * The official harness on a predictions file ({@link #writePredictions} first for a batch), run with the project
     * environment of {@code eval/jllm-swe} in the folder of the predictions (the daemon: {@code DOCKER_HOST} of the job).
     *
     * @param runId the harness run id ({@link #runId} of a batch folder)
     */
    public HarnessCall harnessCommand(Path predictions, String runId, String uv, String dataset, String split, int workers,
                                      List<String> ids) {
        Path abs = predictions.toAbsolutePath().normalize();
        List<String> cmd = new ArrayList<>(List.of(uv, "run", "--project", repo.resolve("eval").resolve("jllm-swe").toString(),
                "python", "-m", HARNESS_MODULE,
                "--dataset_name", dataset,
                "--split", split,
                "--predictions_path", abs.toString(),
                "--max_workers", Integer.toString(workers),
                "--run_id", runId,
                "--cache_level", "env"));
        if (!ids.isEmpty()) {
            cmd.add("--instance_ids");
            cmd.addAll(ids);
        }
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PYTHONUTF8", "1");
        // harnessfix: test output that is not UTF-8 is scored instead of crashing (and, on Windows, LF scripts);
        // winshim, Windows only: swebench 4.x imports the POSIX-only `resource`
        Path swe = repo.resolve("eval").resolve("jllm-swe");
        String old = System.getenv("PYTHONPATH");
        env.put("PYTHONPATH", swe.resolve("harnessfix") + File.pathSeparator + (windows ? swe.resolve("winshim") + File.pathSeparator : "")
                + (old == null ? "" : old));
        return new HarnessCall(cmd, env, abs.getParent());
    }

    /** The harness report {@code *.<runId>.json} in the batch folder (the last by name), if any. */
    public static Optional<JsonNode> findReport(Path batch, String runId) {
        String suffix = "." + runId + ".json";
        try (Stream<Path> s = Files.list(batch)) {
            Optional<Path> f = s.filter(p -> p.getFileName().toString().endsWith(suffix))
                    .max(Comparator.comparing(p -> p.getFileName().toString(), PyFmt.CODE_POINT_ORDER));
            return f.map(MiniScore::readJson);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * After the harness: {@code <batch>/score.json} and {@code <batch>/summary.md} from the predictions, the harness report
     * and the trajectories. Empty (nothing written) when the harness left no report.
     *
     * @param agent the name in the summary title: mini-SWE-agent or opencode
     */
    public static Optional<Path> writeScore(Path batch, String agent, String model, String dataset, String split) {
        String runId = runId(batch);
        Optional<JsonNode> report = findReport(batch, runId);
        if (report.isEmpty()) {
            return Optional.empty();
        }
        ObjectNode score = RunReport.JSON.createObjectNode();
        score.put("agent", agent).put("run_id", runId).put("model", model).put("dataset", dataset).put("split", split);
        ArrayNode instances = score.putArray("instances");
        predictions(batch).keySet().forEach(instances::add);
        ArrayNode resolved = score.putArray("resolved");
        Set<String> seen = new LinkedHashSet<>();
        report.get().path("resolved_ids").forEach(x -> seen.add(PyFmt.str(x)));
        seen.forEach(resolved::add);
        try {
            RunReport.JSON.writerWithDefaultPrettyPrinter().writeValue(batch.resolve("score.json").toFile(), score);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Optional.of(writeSummary(batch));
    }

    /** {@code <batch>/summary.md} from {@code <batch>/score.json} and the trajectories; returns it. */
    public static Path writeSummary(Path batch) {
        Path out = batch.resolve("summary.md");
        PyFmt.writeText(out, renderSummary(batch, readJson(batch.resolve("score.json"))));
        return out;
    }

    static String renderSummary(Path batch, JsonNode score) {
        List<String> ids = new ArrayList<>();
        score.path("instances").forEach(x -> ids.add(PyFmt.str(x)));
        Set<String> resolved = new LinkedHashSet<>();
        score.path("resolved").forEach(x -> resolved.add(PyFmt.str(x)));
        Map<String, Long> tot = zero();
        for (String id : ids) {
            tokens(batch.resolve(id).resolve(id + ".traj.json")).forEach((k, v) -> tot.merge(k, v, Long::sum));
        }
        int n = ids.size();
        long all = tot.values().stream().mapToLong(Long::longValue).sum();
        List<String> totRepr = new ArrayList<>();
        tot.forEach((k, v) -> totRepr.add("'" + k + "': " + v));
        List<String> lines = new ArrayList<>(List.of(
                "# " + score.path("agent").asText("mini-SWE-agent") + " run " + score.path("run_id").asText(""), "",
                "- Model: " + score.path("model").asText(""),
                "- Dataset: " + score.path("dataset").asText("") + " (" + score.path("split").asText("") + ")",
                "- Instances with a prediction: " + n,
                "- Resolved: " + resolved.size() + "/" + n + " (" + PyFmt.fixed(100.0 * resolved.size() / Math.max(n, 1), 1) + "%)",
                "- Tokens: " + all + " total, " + Math.floorDiv(all, Math.max(n, 1)) + " per instance ({" + String.join(", ", totRepr) + "})",
                "", "| Instance | Result |", "|---|---|"));
        for (String id : ids) {
            lines.add("| " + id + " | " + (resolved.contains(id) ? "resolved" : "unresolved") + " |");
        }
        return String.join("\n", lines) + "\n";
    }

    private static Map<String, Long> zero() {
        Map<String, Long> t = new LinkedHashMap<>();
        TOKEN_KEYS.forEach(k -> t.put(k, 0L));
        return t;
    }

    /**
     * Token usage of one instance: {@code tokens.json} next to the trajectory (opencode) holds the totals, else the
     * usage of the trajectory messages is summed (fields differ between versions: best effort).
     */
    public static Map<String, Long> tokens(Path traj) {
        Map<String, Long> t = zero();
        Path flat = traj.getParent().resolve("tokens.json");
        if (Files.isRegularFile(flat)) {
            JsonNode d;
            try {
                d = RunReport.JSON.readTree(flat.toFile());
            } catch (IOException | RuntimeException e) {
                return t;
            }
            for (String k : TOKEN_KEYS) {
                t.put(k, d == null ? 0 : d.path(k).asLong(0));
            }
            return t;
        }
        JsonNode data;
        try {
            data = RunReport.JSON.readTree(traj.toFile());
        } catch (IOException | RuntimeException e) {
            return t;
        }
        return data == null ? t : trajTokens(data);
    }

    /** Uncached input, output, cache read and cache creation tokens of a mini-SWE-agent trajectory (litellm usage, best effort). */
    public static Map<String, Long> trajTokens(JsonNode data) {
        Map<String, Long> t = zero();
        for (JsonNode m : data.path("messages")) {
            JsonNode u = m.path("extra").path("response").path("usage");
            if (!truthy(u)) {
                u = m.path("usage");
            }
            // litellm reports OpenAI-style usage: prompt_tokens already includes the cached and the cache-written tokens
            long prompt = first(u.path("prompt_tokens"), u.path("input_tokens"));
            JsonNode d = u.path("prompt_tokens_details");
            long read = first(d.path("cached_tokens"), u.path("cache_read_input_tokens"));
            long created = first(u.path("cache_creation_input_tokens"), d.path("cache_creation_tokens"));
            t.merge("input", Math.max(prompt - read - created, 0), Long::sum);
            t.merge("output", first(u.path("completion_tokens"), u.path("output_tokens")), Long::sum);
            t.merge("cache_read", read, Long::sum);
            t.merge("cache_creation", created, Long::sum);
        }
        return t;
    }

    /** Thinking tokens of a mini-SWE-agent trajectory: the reasoning tokens of the litellm usage, part of the output. */
    public static long trajThinking(JsonNode data) {
        long thinking = 0;
        for (JsonNode m : data.path("messages")) {
            JsonNode u = m.path("extra").path("response").path("usage");
            if (!truthy(u)) {
                u = m.path("usage");
            }
            thinking += first(u.path("completion_tokens_details").path("reasoning_tokens"),
                    u.path("output_tokens_details").path("reasoning_tokens"));
        }
        return thinking;
    }

    private static boolean truthy(JsonNode n) {
        return !(n == null || n.isMissingNode() || n.isNull() || (n.isContainerNode() && n.isEmpty())
                || (n.isNumber() && n.asDouble() == 0) || (n.isTextual() && n.textValue().isEmpty())
                || (n.isBoolean() && !n.booleanValue()));
    }

    /** {@code a or b or 0} of two counts. */
    private static long first(JsonNode a, JsonNode b) {
        return truthy(a) ? a.asLong() : truthy(b) ? b.asLong() : 0;
    }

    /** The {@code docker rmi} command of every instance image of the batch's predictions. */
    public static List<List<String>> pruneCommands(Path batch, String docker) {
        List<List<String>> out = new ArrayList<>();
        for (String id : predictions(batch).keySet()) {
            out.add(List.of(docker, "rmi", imageKey(id)));
        }
        return out;
    }

    private static JsonNode readJson(Path f) {
        try {
            return RunReport.JSON.readTree(f.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException("unreadable " + f, e);
        }
    }
}
