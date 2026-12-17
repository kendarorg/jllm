package org.kendar.llm.evalrunner.driver;

import org.kendar.llm.evalrunner.DockerHost;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Tools;
import org.kendar.llm.evalrunner.job.JobManager;

import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Helpers shared by the drivers: tools, stamps, the plan text. */
final class Steps {

    static final String DEFAULT_DATASET = "MariusHobbhahn/swe-bench-verified-mini";
    static final String DEFAULT_SPLIT = "test";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_@%+=:,./\\\\^$()|-]+");

    private Steps() {
    }

    static String tool(String name, Map<String, String> env) {
        return Tools.find(name, env).map(Path::toString).orElseThrow(() ->
                new RunnerException(409, "missing_tool", name + " not found on the PATH (see Checks)"));
    }

    static String stamp(Clock clock) {
        return STAMP.format(clock.instant().atZone(ZoneId.systemDefault()));
    }

    static List<String> cmd(String program, Object... args) {
        List<String> out = new ArrayList<>();
        out.add(program);
        for (Object arg : args) {
            if (arg instanceof List<?> list) {
                list.forEach(a -> out.add(String.valueOf(a)));
            } else {
                out.add(String.valueOf(arg));
            }
        }
        return out;
    }

    static List<String> cmd(List<String> prefix, Object... args) {
        List<String> out = cmd(prefix.get(0), args);
        out.addAll(1, prefix.subList(1, prefix.size()));
        return out;
    }

    /** The instance ids of a dataset, sorted, the first {@code limit} when given. */
    static List<String> listIds(JobManager.JobContext job, Driver.Context context, String dataset, String split, String limit) {
        job.log("instances of " + dataset + " (" + split + ")" + (limit.isEmpty() ? "" : ", the first " + limit));
        try {
            return context.ids().ids(dataset, split, limit.isEmpty() ? null : Integer.valueOf(limit));
        } catch (Exception e) {
            throw new RunnerException(500, "list_failed", "listing the instances of " + dataset + " failed: " + e.getMessage());
        }
    }

    /** Re-renders the summaries the runners left as raw data (run.json / score.json) under a results folder. */
    static void renderSummaries(JobManager.JobContext job, org.kendar.llm.evalrunner.report.Reports reports, Path dir) {
        for (Path written : reports.renderSummaries(dir, job.jobId())) {
            job.log("summary: " + written);
        }
    }

    /** Total and record of a run whose batches are all done. */
    static void finishRun(JobManager.JobContext job, org.kendar.llm.evalrunner.report.Reports reports, String bench, String stamp) {
        org.kendar.llm.evalrunner.report.Reports.Recorded recorded = reports.finishRun(bench, stamp, job.jobId());
        job.log("run " + bench + " " + stamp + ": " + switch (recorded) {
            case RECORDED -> "total written, recorded in eval/data";
            case ALREADY -> "total written, replaced in eval/data";
            case NOTHING -> "total written; not recorded (not complete or not final)";
        });
    }

    /**
     * {@code DOCKER_HOST} for the steps that touch Docker: the daemon chosen from the job's environment. Null (logged)
     * when no daemon answers.
     */
    static Map<String, String> docker(JobManager.JobContext job, Driver.Context context) {
        try {
            DockerHost.Selection s = context.docker().select(job.env());
            if (s.warning() != null) {
                job.log(s.warning());
            }
            job.log("docker daemon: " + s.host());
            return Map.of("DOCKER_HOST", s.host());
        } catch (DockerHost.NotReachable e) {
            job.log("ERROR: " + e.getMessage());
            return null;
        }
    }

    /** A step of a job: a command or an in-process call; its exit code. */
    @FunctionalInterface
    interface Attempt {
        int run() throws Exception;
    }

    /** Runs a command, and once more when it fails (not when the provider refuses for quota: exit 75). */
    static int withRetry(JobManager.JobContext job, String what, List<String> command, Path dir, Map<String, String> env)
            throws Exception {
        return withRetry(job, what, () -> job.exec(command, dir, env));
    }

    /** Runs a step, and once more when it fails (not when the provider refuses for quota: exit 75). */
    static int withRetry(JobManager.JobContext job, String what, Attempt step) throws Exception {
        int exit = step.run();
        if (exit != 0 && exit != 75) {
            job.log("WARN: " + what + " failed (exit " + exit + "), retrying once");
            exit = step.run();
        }
        return exit;
    }

    static <T> List<List<T>> batches(List<T> items, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i += size) {
            out.add(items.subList(i, Math.min(i + size, items.size())));
        }
        return out;
    }

    /** One command as text, short program names. */
    static String show(List<String> command) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < command.size(); i++) {
            String arg = command.get(i);
            if (i == 0) {
                arg = Path.of(arg).getFileName().toString().replaceFirst("(?i)\\.(exe|cmd|bat)$", "");
            }
            parts.add(SAFE.matcher(arg).matches() ? arg : "'" + arg.replace("'", "'\\''") + "'");
        }
        return String.join(" ", parts);
    }

    static String lines(String... lines) {
        return String.join("\n", Arrays.stream(lines).filter(l -> l != null && !l.isEmpty()).toList());
    }
}
