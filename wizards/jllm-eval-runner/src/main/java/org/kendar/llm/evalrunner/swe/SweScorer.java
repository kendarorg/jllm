package org.kendar.llm.evalrunner.swe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.evalrunner.Tools;
import org.kendar.llm.evalrunner.report.MiniScore;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Scoring with the official harness ({@code python -m swebench.harness.run_evaluation}, the only Python left of the jllm
 * SWE-bench run; Docker). After the harness its report JSON is read and {@code resolved} / {@code unresolved} /
 * {@code error} is written per instance into {@code run.json}; the report label becomes "Resolved".
 */
public final class SweScorer {

    /** Free disk the Docker root should have for the prebuilt images with {@code --cache_level env}. */
    public static final int MIN_FREE_GB = 150;
    /** The harness's traceback, written next to the trial when it crashes. */
    public static final String ERROR_LOG = "harness-error.log";
    private static final byte[] TRACEBACK = "Traceback (most recent call last)".getBytes(StandardCharsets.UTF_8);

    /** One harness run on a predictions file; its exit code. */
    @FunctionalInterface
    public interface Harness {
        int run(Path predictions, String runId, Path cwd, String dataset, String split, int workers, List<String> ids)
                throws IOException, InterruptedException;
    }

    private SweScorer() {
    }

    /**
     * The official harness as a child process ({@code uv run --project eval/jllm-swe python -m ...}, the command of
     * {@link MiniScore#harnessCommand}) against the daemon of {@code env}. Its stdout goes to the log; its stderr too,
     * until a Python traceback starts: the whole stderr then goes to {@link #ERROR_LOG} when the harness fails.
     */
    public static Harness process(Path repo, Map<String, String> env, Consumer<String> log) {
        return (predictions, runId, cwd, dataset, split, workers, ids) -> {
            String uv = Tools.find("uv", env).map(Path::toString).orElseThrow(() -> new IOException("uv not found on the PATH"));
            MiniScore.HarnessCall call = new MiniScore(repo).harnessCommand(predictions, runId, uv, dataset, split, workers, ids);
            Path errorLog = cwd.resolve(ERROR_LOG);
            Files.deleteIfExists(errorLog);
            log.accept("$ " + String.join(" ", call.command()));
            ProcessBuilder b = new ProcessBuilder(call.command()).directory(call.cwd().toFile());
            Map<String, String> all = new HashMap<>(env);
            all.putAll(call.env());
            b.environment().clear();
            all.forEach((k, v) -> {
                if (k != null && v != null) {
                    b.environment().put(k, v);
                }
            });
            Process p = b.start();
            p.getOutputStream().close();
            Thread out = new Thread(() -> lines(p.getInputStream(), log), "harness-out");
            out.setDaemon(true);
            out.start();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            boolean hide = false;
            StringBuilder line = new StringBuilder();
            try (InputStream err = p.getErrorStream()) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = err.read(chunk)) >= 0) {
                    buf.write(chunk, 0, n);
                    hide = hide || indexOf(buf.toByteArray(), TRACEBACK) >= 0;
                    if (!hide) {
                        relay(new String(chunk, 0, n, StandardCharsets.UTF_8), line, log);
                    }
                }
            }
            int code;
            try {
                code = p.waitFor();
            } catch (InterruptedException e) {
                p.destroyForcibly();
                throw e;
            }
            out.join(10_000);
            if (!line.isEmpty() && !hide) {
                log.accept(line.toString());
            }
            if (code != 0 && hide) {
                Files.write(errorLog, buf.toByteArray());
            }
            return code;
        };
    }

    private static void relay(String text, StringBuilder line, Consumer<String> log) {
        for (char c : text.toCharArray()) {
            if (c == '\n') {
                log.accept(line.toString().replace("\r", ""));
                line.setLength(0);
            } else {
                line.append(c);
            }
        }
    }

    private static void lines(InputStream in, Consumer<String> log) {
        try (InputStream s = in) {
            StringBuilder line = new StringBuilder();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = s.read(chunk)) >= 0) {
                relay(new String(chunk, 0, n, StandardCharsets.UTF_8), line, log);
            }
            if (!line.isEmpty()) {
                log.accept(line.toString());
            }
        } catch (IOException ignored) {
            // killed
        }
    }

    private static int indexOf(byte[] data, byte[] pattern) {
        outer:
        for (int i = 0; i + pattern.length <= data.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** The last line of the harness traceback (the exception), or null when it left none. */
    public static String harnessError(Path cwd) throws IOException {
        Path log = cwd.resolve(ERROR_LOG);
        if (!Files.isRegularFile(log)) {
            return null;
        }
        List<String> lines = PyFmt.splitLines(PyFmt.readTextLenient(log)).stream().map(String::strip).filter(x -> !x.isEmpty()).toList();
        return lines.isEmpty() ? null : lines.get(lines.size() - 1);
    }

    /**
     * {@code instance_id -> resolved | unresolved | error} from a harness report. Empty patches are unresolved; an
     * instance the harness did not finish is an error.
     */
    public static Map<String, String> outcomes(JsonNode report, List<String> submitted) {
        Set<String> resolved = new HashSet<>();
        report.path("resolved_ids").forEach(x -> resolved.add(x.asText()));
        Set<String> unresolved = new HashSet<>();
        report.path("unresolved_ids").forEach(x -> unresolved.add(x.asText()));
        report.path("empty_patch_ids").forEach(x -> unresolved.add(x.asText()));
        Map<String, String> out = new LinkedHashMap<>();
        for (String i : submitted) {
            out.put(i, resolved.contains(i) ? "resolved" : unresolved.contains(i) ? "unresolved" : "error");
        }
        return out;
    }

    /** Writes the outcomes of one trial into the rows (a setup failure is an error, not unresolved). */
    public static void merge(RunState state, int trial, Map<String, String> outcomes) {
        for (ObjectNode r : state.rows()) {
            String id = r.path("task_id").asText();
            if (r.path("trial").asInt() == trial && outcomes.containsKey(id)) {
                r.put("resolution", SweRunner.SETUP_OUTCOMES.contains(r.path("outcome").asText()) ? "error" : outcomes.get(id));
            }
        }
    }

    /**
     * Scores every trial of a complete run and rewrites {@code run.json}. False when the run is incomplete (never scored)
     * or a harness run left no report.
     */
    public static boolean score(RunState state, Path runDir, int workers, Harness harness, Consumer<String> log)
            throws IOException, InterruptedException {
        RunSpec spec = state.spec();
        if (state.unfinished() != 0) {
            log.accept("run is incomplete: not scored");
            return false;
        }
        boolean ok = true;
        for (int t = 1; t <= spec.trials(); t++) {
            Path tdir = SweRunner.trialDir(runDir, t);
            Path pred = tdir.resolve("predictions.jsonl");
            List<JsonNode> lines = new java.util.ArrayList<>();
            for (String line : PyFmt.splitLines(Files.readString(pred, StandardCharsets.UTF_8))) {
                if (!line.isBlank()) {
                    lines.add(PyJson.MAPPER.readTree(line));
                }
            }
            List<String> submitted = lines.stream().map(p -> p.path("instance_id").asText()).toList();
            String runId = runDir.getFileName() + "-t" + t;
            Map<String, String> outcomes;
            if (lines.stream().allMatch(p -> p.path("model_patch").asText().isBlank())) {
                outcomes = new LinkedHashMap<>(); // nothing to evaluate: the harness refuses empty input
                for (String i : submitted) {
                    outcomes.put(i, "unresolved");
                }
            } else {
                int code = harness.run(pred.toAbsolutePath(), runId, tdir, spec.dataset(), spec.split(), workers, submitted);
                Optional<JsonNode> report = MiniScore.findReport(tdir, runId);
                if (report.isEmpty()) {
                    log.accept("ERROR: trial " + t + ": the scoring harness wrote no report (exit " + code + ")");
                    String err = harnessError(tdir);
                    if (err != null) {
                        log.accept("  cause: " + err + "\n  traceback: " + tdir.resolve(ERROR_LOG));
                        if (err.toLowerCase(java.util.Locale.ROOT).contains("timed out") || err.contains("ConnectionError")) {
                            log.accept("  the Docker daemon did not answer: check `docker ps -a` for a stuck container, "
                                    + "remove it, then rerun with --resume");
                        }
                    }
                    ok = false;
                    continue;
                }
                outcomes = outcomes(report.get(), submitted);
            }
            merge(state, t, outcomes);
        }
        if (ok) {
            state.scored(true);
        }
        state.save();
        return ok;
    }
}
