package org.kendar.llm.evalrunner.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Workspace;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.BenchCatalog;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.driver.Drivers;
import org.kendar.llm.evalrunner.driver.Driver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The process that runs one job, started detached by the runner so the job outlives it: writes {@code <id>.pid},
 * runs the steps with their output appended to {@code <id>.log}, writes the record {@code <id>.json} and removes the
 * pid file. A stop request of the runner ({@code <id>.stop}) runs the cleanups of the running step first (see
 * {@link #watchStop}). Usage: {@code JobWorker <job file>}.
 */
public final class JobWorker implements JobManager.JobContext {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long STOP_POLL_MS = 250;

    private final OutputStream out;
    private final Map<String, String> env;
    private String jobId;

    JobWorker(OutputStream out, Map<String, String> env) {
        this.out = out;
        this.env = env;
    }

    @Override
    public String jobId() {
        return jobId;
    }

    public static void main(String[] args) throws Exception {
        Path jobPath = Path.of(args[0]).toAbsolutePath();
        Path logDir = jobPath.getParent();
        JobFile job = MAPPER.readValue(jobPath.toFile(), JobFile.class);
        Path pid = logDir.resolve(job.id() + ".pid");
        Path stop = logDir.resolve(job.id() + JobManager.STOP_SUFFIX);
        Files.deleteIfExists(stop);
        long start = ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
        Files.writeString(pid, ProcessHandle.current().pid() + " " + start, StandardCharsets.UTF_8);
        int exit;
        try (OutputStream log = Files.newOutputStream(logDir.resolve(job.id() + ".log"),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            JobWorker worker = new JobWorker(log, System.getenv());
            worker.watchStop(stop);
            exit = worker.runJob(job);
            long ended = System.currentTimeMillis();
            JobManager.State state = exit == 0 ? JobManager.State.SUCCEEDED : JobManager.State.FAILED;
            worker.log("");
            worker.log("runner: " + state.name().toLowerCase() + ", exit code " + exit + ", "
                    + Duration.ofMillis(ended - job.startedAt()).toSeconds() + " s");
            JobManager.writeRecord(logDir, job, state, exit, ended);
        } finally {
            Files.deleteIfExists(pid);
        }
        System.exit(exit);
    }

    /**
     * Watches for the stop request of the runner ({@code <id>.stop}): then the registered cleanups run (the job's
     * containers), the processes the job started are killed and the worker exits with 130. The same on every OS; a
     * hard kill alone would leave the containers behind (Windows has no signal the JVM sees).
     */
    void watchStop(Path stop) {
        Thread watcher = new Thread(() -> {
            try {
                while (!Files.exists(stop)) {
                    Thread.sleep(STOP_POLL_MS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            log("");
            log("runner: stop requested: removing the job's containers");
            Cleanups.runAll();
            ProcessHandle.current().descendants().forEach(ProcessHandle::destroyForcibly);
            log("runner: cleanup done");
            System.exit(130);
        }, "stop-watcher");
        watcher.setDaemon(true);
        watcher.start();
    }

    int runJob(JobFile job) {
        jobId = job.id();
        try {
            return script(job).run(this);
        } catch (RunnerException e) {
            log("ERROR: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            log("ERROR: " + e);
            return 1;
        }
    }

    static JobManager.JobScript script(JobFile job) {
        Workspace workspace = new Workspace(Path.of(job.repo()));
        if ("exec".equals(job.kind())) {
            Path dir = Path.of(job.workdir());
            return context -> context.exec(job.command(), dir, Map.of());
        }
        if ("step".equals(job.kind())) {
            // command: the class of a JobManager.Step (public, no-argument constructor), then its arguments
            return context -> context.call((JobManager.Step) Class.forName(job.command().get(0)).getConstructor().newInstance(),
                    job.command().subList(1, job.command().size()), Map.of());
        }
        Bench bench = BenchCatalog.load().get(job.bench());
        CommandBuilder.Command command = CommandBuilder.build(bench, job.values(), workspace);
        Clock clock = Clock.fixed(Instant.ofEpochMilli(job.startedAt()), ZoneId.systemDefault());
        return Drivers.get(bench.driver()).plan(bench, command, Driver.Context.of(workspace, System.getenv(), clock)).script();
    }

    @Override
    public Map<String, String> env() {
        return env;
    }

    @Override
    public void log(String line) {
        write((line + System.lineSeparator()).getBytes(StandardCharsets.UTF_8), 0, -1);
    }

    private void write(byte[] bytes, int from, int length) {
        synchronized (out) {
            try {
                out.write(bytes, from, length < 0 ? bytes.length : length);
                out.flush();
            } catch (IOException ignored) {
                // the log is best effort
            }
        }
    }

    private Process start(List<String> command, Path dir, Map<String, String> extraEnv, boolean mergeErrors)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile())
                .redirectErrorStream(mergeErrors).redirectInput(ProcessBuilder.Redirect.PIPE);
        Map<String, String> all = new HashMap<>(env);
        all.putAll(extraEnv);
        Map<String, String> target = builder.environment();
        target.clear();
        all.forEach((name, value) -> {
            if (value != null) {
                target.put(name, value);
            }
        });
        Process started = builder.start();
        started.getOutputStream().close(); // no terminal: nothing ever waits for an answer
        return started;
    }

    @Override
    public int exec(List<String> command, Path dir, Map<String, String> extraEnv) throws InterruptedException {
        log("$ " + String.join(" ", command));
        try {
            Process p = start(command, dir, extraEnv, true);
            try (InputStream in = p.getInputStream()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    write(buffer, 0, read);
                }
            } catch (IOException ignored) {
                // the process was killed
            }
            return p.waitFor();
        } catch (IOException e) {
            log("ERROR: could not start " + command.get(0) + ": " + e.getMessage());
            return 127;
        }
    }

    @Override
    public JobManager.Captured capture(List<String> command, Path dir, Map<String, String> extraEnv) throws InterruptedException {
        log("$ " + String.join(" ", command));
        try {
            Process p = start(command, dir, extraEnv, false);
            Thread errors = new Thread(() -> {
                try (InputStream err = p.getErrorStream()) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = err.read(buffer)) >= 0) {
                        write(buffer, 0, read);
                    }
                } catch (IOException ignored) {
                    // the process was killed
                }
            });
            errors.setDaemon(true);
            errors.start();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                in.transferTo(output);
            } catch (IOException ignored) {
                // the process was killed
            }
            int exit = p.waitFor();
            errors.join(5000);
            return new JobManager.Captured(exit, output.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log("ERROR: could not start " + command.get(0) + ": " + e.getMessage());
            return new JobManager.Captured(127, "");
        }
    }

    @Override
    public int call(JobManager.Step step, List<String> args, Map<String, String> extraEnv) throws Exception {
        log("$ " + step.name() + (args.isEmpty() ? "" : " " + String.join(" ", args)) + "   (in the runner)");
        Map<String, String> all = new HashMap<>(env);
        all.putAll(extraEnv);
        return step.run(this, args, all);
    }

    @Override
    public void sleep(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }
}
