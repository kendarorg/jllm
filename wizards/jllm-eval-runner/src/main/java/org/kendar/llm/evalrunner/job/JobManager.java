package org.kendar.llm.evalrunner.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Tools;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Runs one job at a time (benchmarks and model evals share rate limits, model servers and the machine, and skew each
 * other's results). A job runs in its own worker process ({@link JobWorker}), started detached: stopping the runner
 * does not stop the job, and a restarted runner finds it again through {@code <id>.pid}. All state is in the log
 * folder: {@code <id>.job.json} (what runs), {@code <id>.pid} (while it runs), {@code <id>.log}, {@code <id>.json}
 * (the record, when it ended).
 */
public final class JobManager {

    public enum State {RUNNING, SUCCEEDED, FAILED, STOPPED}

    /** The steps of a job; the return value is the exit code of the job. */
    @FunctionalInterface
    public interface JobScript {
        int run(JobContext context) throws Exception;
    }

    /** What a job script can do: run commands (output to the log), read a command's output, write to the log. */
    public interface JobContext {
        /** The id of the job: the name of its files under {@code eval/results/_runner}. */
        String jobId();

        /** The environment of every command of the job. */
        Map<String, String> env();

        void log(String line);

        /** Runs a command, its output to the log; the exit code. */
        int exec(List<String> command, Path dir, Map<String, String> extraEnv) throws InterruptedException;

        /** Runs a command and returns its standard output (its errors go to the log). */
        Captured capture(List<String> command, Path dir, Map<String, String> extraEnv) throws InterruptedException;

        void sleep(long millis) throws InterruptedException;

        /**
         * Runs a step inside the worker process (logged like a command); its exit code. The step gets the job's
         * environment with {@code extraEnv} over it.
         */
        int call(Step step, List<String> args, Map<String, String> extraEnv) throws Exception;
    }

    /** A benchmark runner that runs in the job's own process, with command-line style arguments. */
    public interface Step {
        /** The name shown in the log and the plan. */
        String name();

        int run(JobContext job, List<String> args, Map<String, String> env) throws Exception;
    }

    public record Captured(int exitCode, String output) {
        public List<String> lines() {
            return output.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
        }
    }

    public record Info(String id, String bench, String title, String display, String workdir, State state,
                       Integer exitCode, long startedAt, Long endedAt, String log) {
    }

    public record LogChunk(long offset, long next, String text, boolean done) {
    }

    /** Starts the worker process of a job file with the job's environment. */
    @FunctionalInterface
    public interface Launcher {
        Process launch(Path jobFile, Path log, Map<String, String> env) throws IOException;
    }

    /** The stop request the worker watches for: {@code <id>.stop} in the log folder. */
    static final String STOP_SUFFIX = ".stop";
    static final long STOP_WAIT_SECONDS = 30;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Pattern ID = Pattern.compile("\\d{8}-\\d{6}-[A-Za-z0-9-]+");
    private static final int MAX_CHUNK = 256 * 1024;
    private static final long START_TOLERANCE_MS = 2000;

    private final Path logDir;
    private final Clock clock;
    private final Launcher launcher;
    private String current;

    public JobManager(Path logDir, Clock clock) {
        this(logDir, clock, JobManager::launchDetached);
    }

    public JobManager(Path logDir, Clock clock, Launcher launcher) {
        this.logDir = logDir;
        this.clock = clock;
        this.launcher = launcher;
        adopt();
    }

    /**
     * The worker in its own process, detached from the runner's terminal: on Windows {@code javaw} (no console, so
     * Ctrl+C and closing the runner's window do not reach it); elsewhere with SIGINT and SIGHUP ignored, which the JVM
     * and the job's commands inherit.
     */
    static Process launchDetached(Path jobFile, Path log, Map<String, String> env) throws IOException {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        List<String> command = new ArrayList<>();
        if (Tools.WINDOWS) {
            Path javaw = bin.resolve("javaw.exe");
            command.add((Files.isRegularFile(javaw) ? javaw : bin.resolve("java.exe")).toString());
        } else {
            command.addAll(List.of("/bin/sh", "-c", "trap '' INT HUP; exec \"$0\" \"$@\"", bin.resolve("java").toString()));
        }
        command.addAll(List.of("-Xmx256m", "-cp", System.getProperty("java.class.path"), JobWorker.class.getName(),
                jobFile.toString()));
        ProcessBuilder builder = new ProcessBuilder(command).directory(jobFile.getParent().toFile())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                .redirectInput(ProcessBuilder.Redirect.PIPE);
        builder.environment().clear();
        env.forEach((name, value) -> {
            if (value != null) {
                builder.environment().put(name, value);
            }
        });
        Process process = builder.start();
        process.getOutputStream().close();
        return process;
    }

    /** Starts the job; refused while another one runs. */
    public synchronized Info start(JobFile job, Map<String, String> env) {
        if (running()) {
            throw RunnerException.conflict("A job is running (" + read(current).title()
                    + "): stop it or wait for it to end. Only one evaluation runs at a time.");
        }
        try {
            Files.createDirectories(logDir);
            long now = clock.millis();
            String id = STAMP.format(Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault())) + "-" + job.bench();
            JobFile file = job.withId(id, now);
            Path jobPath = logDir.resolve(id + ".job.json");
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(jobPath.toFile(), file);
            Path log = logDir.resolve(id + ".log");
            Files.writeString(log, file.display() + System.lineSeparator() + "(in " + file.workdir() + ")"
                    + System.lineSeparator() + System.lineSeparator(), StandardCharsets.UTF_8);
            Process process = launcher.launch(jobPath, log, env);
            current = id;
            // the worker writes its pid first: wait for it, or for the worker to fail
            Path pid = logDir.resolve(id + ".pid");
            for (int i = 0; i < 200 && !Files.exists(pid) && !Files.exists(record(id)) && process.isAlive(); i++) {
                process.waitFor(50, TimeUnit.MILLISECONDS); // keeps the monitor: no second job may start meanwhile
            }
            if (!Files.exists(pid) && !Files.exists(record(id))) {
                if (process.isAlive()) {
                    Files.writeString(pid, process.pid() + " 0", StandardCharsets.UTF_8);
                } else {
                    note(log, "runner: the job worker ended at once (exit " + process.exitValue() + ")");
                    writeRecord(logDir, file, State.FAILED, process.exitValue(), clock.millis());
                }
            }
            return info(id);
        } catch (IOException e) {
            throw new RunnerException(500, "start_failed", "Could not start: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RunnerException(500, "start_failed", "Interrupted");
        }
    }

    /**
     * Stops the running job. The worker is asked first ({@code <id>.stop}): it removes the containers of its running
     * step, kills the processes it started and exits. A worker still alive after {@link #STOP_WAIT_SECONDS} is killed
     * with every process it started (its containers may stay then).
     */
    public synchronized Info stop() {
        if (!running()) {
            throw RunnerException.conflict("No job is running");
        }
        String id = current;
        Path log = logDir.resolve(id + ".log");
        Path request = logDir.resolve(id + STOP_SUFFIX);
        note(log, "runner: stop requested");
        worker(id).ifPresent(handle -> {
            List<ProcessHandle> tree = new ArrayList<>(handle.descendants().toList());
            try {
                Files.writeString(request, "stop", StandardCharsets.UTF_8);
                handle.onExit().get(STOP_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (Exception e) {
                note(log, "runner: the job did not stop within " + STOP_WAIT_SECONDS + " s: killed (Docker containers it started may stay: docker ps)");
                handle.destroy();
                tree.forEach(ProcessHandle::destroy);
                try {
                    handle.onExit().get(10, TimeUnit.SECONDS);
                } catch (Exception again) {
                    handle.destroyForcibly();
                }
            }
            tree.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        });
        try {
            Files.deleteIfExists(request);
            Files.deleteIfExists(logDir.resolve(id + ".pid"));
            note(log, "runner: stopped");
            writeRecord(logDir, read(id), State.STOPPED, 130, clock.millis());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return info(id);
    }

    /** The running job, else the last one started by this runner; null when none. */
    public synchronized Info current() {
        running();
        return current == null ? null : info(current);
    }

    public synchronized boolean running() {
        if (current == null) {
            return false;
        }
        if (worker(current).isPresent()) {
            return true;
        }
        settle(current);
        return false;
    }

    /** Jobs of this and earlier sessions, newest first. */
    public synchronized List<Info> history() {
        running();
        List<Info> out = new ArrayList<>();
        if (Files.isDirectory(logDir)) {
            try (Stream<Path> list = Files.list(logDir)) {
                list.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".job.json"))
                        .map(n -> n.substring(0, n.length() - ".job.json".length()))
                        .forEach(id -> {
                            try {
                                out.add(info(id));
                            } catch (RuntimeException ignored) {
                                // a broken job file is skipped
                            }
                        });
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        out.sort(Comparator.comparing(Info::id).reversed());
        return out;
    }

    /** Output of a job from a byte offset; the text ends on a whole UTF-8 character. */
    public LogChunk log(String id, long offset) {
        if (id == null || !ID.matcher(id).matches()) {
            throw RunnerException.badRequest("Invalid job id");
        }
        Path log = logDir.resolve(id + ".log");
        if (!Files.isRegularFile(log)) {
            throw RunnerException.notFound("No job " + id);
        }
        boolean done;
        synchronized (this) {
            done = !(id.equals(current) && running());
        }
        try (RandomAccessFile file = new RandomAccessFile(log.toFile(), "r")) {
            long length = file.length();
            long from = Math.max(0, Math.min(offset, length));
            int size = (int) Math.min(MAX_CHUNK, length - from);
            byte[] bytes = new byte[size];
            file.seek(from);
            file.readFully(bytes);
            int whole = wholeUtf8(bytes, size);
            boolean all = from + whole >= length;
            return new LogChunk(from, from + whole, new String(bytes, 0, whole, StandardCharsets.UTF_8), done && all);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** At startup: a job whose worker still runs is the current one; the pid files of ended workers are removed. */
    private void adopt() {
        if (!Files.isDirectory(logDir)) {
            return;
        }
        try (Stream<Path> list = Files.list(logDir)) {
            for (Path pid : list.filter(p -> p.getFileName().toString().endsWith(".pid")).sorted().toList()) {
                String name = pid.getFileName().toString();
                String id = name.substring(0, name.length() - ".pid".length());
                if (worker(id).isPresent()) {
                    current = id;
                } else {
                    settle(id);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A job whose worker is gone: pid file removed, and a record when the worker could not write one. */
    private void settle(String id) {
        try {
            if (Files.deleteIfExists(logDir.resolve(id + ".pid")) && !Files.exists(record(id))
                    && Files.exists(logDir.resolve(id + ".job.json"))) {
                note(logDir.resolve(id + ".log"), "runner: the job worker is gone without a record (killed, or the machine stopped)");
                writeRecord(logDir, read(id), State.FAILED, null, clock.millis());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The live worker process of a job: the pid of its pid file, started when the file says (pid reuse). */
    private Optional<ProcessHandle> worker(String id) {
        Path pid = logDir.resolve(id + ".pid");
        try {
            if (!Files.isRegularFile(pid)) {
                return Optional.empty();
            }
            String[] parts = Files.readString(pid, StandardCharsets.UTF_8).strip().split("\\s+");
            long started = parts.length > 1 ? Long.parseLong(parts[1]) : 0;
            return ProcessHandle.of(Long.parseLong(parts[0])).filter(ProcessHandle::isAlive).filter(h -> started == 0
                    || h.info().startInstant().map(i -> Math.abs(i.toEpochMilli() - started) < START_TOLERANCE_MS).orElse(true));
        } catch (IOException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    private Info info(String id) {
        Path record = record(id);
        if (Files.isRegularFile(record)) {
            try {
                return MAPPER.readValue(record.toFile(), Info.class);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        JobFile job = read(id);
        return new Info(id, job.bench(), job.title(), job.display(), job.workdir(), State.RUNNING, null,
                job.startedAt(), null, id + ".log");
    }

    private JobFile read(String id) {
        try {
            return MAPPER.readValue(logDir.resolve(id + ".job.json").toFile(), JobFile.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path record(String id) {
        return logDir.resolve(id + ".json");
    }

    static void writeRecord(Path logDir, JobFile job, State state, Integer exit, long ended) throws IOException {
        Info info = new Info(job.id(), job.bench(), job.title(), job.display(), job.workdir(), state, exit,
                job.startedAt(), ended, job.id() + ".log");
        Path tmp = logDir.resolve(job.id() + ".json.tmp");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), info);
        Files.move(tmp, logDir.resolve(job.id() + ".json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /** The length of the bytes without a UTF-8 sequence cut at the end. */
    static int wholeUtf8(byte[] bytes, int length) {
        int i = length - 1;
        int continuation = 0;
        while (i >= 0 && continuation < 3 && (bytes[i] & 0xC0) == 0x80) {
            i--;
            continuation++;
        }
        if (i < 0) {
            return length;
        }
        int lead = bytes[i] & 0xFF;
        int expected = lead >= 0xF0 ? 3 : lead >= 0xE0 ? 2 : lead >= 0xC0 ? 1 : 0;
        return expected > continuation ? i : length;
    }

    private static void note(Path log, String line) {
        try {
            Files.writeString(log, System.lineSeparator() + line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // the log is best effort
        }
    }
}
