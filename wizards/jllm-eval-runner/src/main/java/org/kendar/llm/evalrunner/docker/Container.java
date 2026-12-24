package org.kendar.llm.evalrunner.docker;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * One container per instance (or task) and trial. The output of a command is never read from an attached exec (a
 * daemon reached through {@code wslrelay} returns it empty with exit code 0): every command writes its stdout, stderr
 * and exit status into files of {@link #outDir()}, the exit status file is polled and the files are read back with
 * {@code docker cp}. {@link #remove()} is also the hard-timeout kill.
 */
public final class Container {

    public static final String JLLM_DIR = "/jllm";
    public static final String OUT_DIR = "/jllm/out";
    private static final Pattern STATUS = Pattern.compile("-?\\d+");
    private static final Pattern UNSAFE = Pattern.compile("[^A-Za-z0-9_.-]");
    private static final long FIRST_POLL_MS = 50;
    private static final long MAX_POLL_MS = 1000;
    /** Polls at the longest pause between two checks that the container still runs. */
    private static final int ALIVE_EVERY = 10;

    private final DockerCli docker;
    private final DockerCli.ContainerSpec spec;
    private final String outDir;
    private final AtomicInteger execs = new AtomicInteger();
    private volatile boolean started;

    /** @param outDir the folder of the exec files; it must exist in the container before the first {@link #sh}. */
    public Container(DockerCli docker, DockerCli.ContainerSpec spec, String outDir) {
        this.docker = docker;
        this.spec = spec;
        this.outDir = outDir;
    }

    public Container(DockerCli docker, DockerCli.ContainerSpec spec) {
        this(docker, spec, OUT_DIR);
    }

    /** A container name from parts: other characters than {@code [A-Za-z0-9_.-]} become {@code -}, at most 120. */
    public static String safeName(String... parts) {
        String name = UNSAFE.matcher(String.join("-", parts)).replaceAll("-");
        return name.length() > 120 ? name.substring(0, 120) : name;
    }

    public String name() {
        return spec.name();
    }

    public String outDir() {
        return outDir;
    }

    public DockerCli docker() {
        return docker;
    }

    /**
     * Removes a leftover container of the same name, then creates and starts this one with {@link #JLLM_DIR} (the
     * working folder of {@link #sh(String, Duration)}) and {@link #outDir()} in place.
     */
    public void start() {
        docker.removeContainer(spec.name());
        started = true;
        docker.runDetached(spec);
        Set<String> paths = new LinkedHashSet<>();
        for (String dir : List.of(JLLM_DIR, outDir)) {
            StringBuilder path = new StringBuilder();
            for (String part : dir.split("/")) {
                if (!part.isEmpty()) {
                    path.append(path.length() == 0 ? "" : "/").append(part);
                    paths.add(path.toString());
                }
            }
        }
        Tar dirs = new Tar();
        paths.forEach(dirs::dir);
        put(dirs);
    }

    /** Extracts a tar at {@code /}. */
    public void put(Tar tar) {
        docker.put(spec.name(), tar);
    }

    /** A file of the container written to {@code target}, streamed; false when it does not exist. */
    public boolean copyOut(String path, Path target) {
        return docker.copyOut(spec.name(), path, target);
    }

    /** A file of the container, null when it does not exist. */
    public byte[] read(String path) {
        return docker.read(spec.name(), path);
    }

    /** {@link #sh(String, Map, Duration, String, String)} as root in {@link #JLLM_DIR}, without extra variables. */
    public Exec sh(String script, Duration timeout) {
        return sh(script, Map.of(), timeout, JLLM_DIR, "root");
    }

    /**
     * Runs {@code bash -c script}; {@code rc} null: still running after {@code timeout}. The variables of {@code env}
     * (a key) are given to this exec only.
     */
    public Exec sh(String script, Map<String, String> env, Duration timeout, String workdir, String user) {
        String tag = outDir + "/x" + execs.incrementAndGet() + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        String wrapped = "( " + script + " ) > " + tag + ".out 2> " + tag + ".err; echo $? > " + tag + ".rc";
        docker.execDetached(spec.name(), user, workdir, env, List.of("/bin/bash", "-c", wrapped));
        long deadline = System.nanoTime() + timeout.toNanos();
        long delay = FIRST_POLL_MS;
        int longPolls = 0;
        Integer rc = null;
        while (true) {
            String status = DockerCli.text(read(tag + ".rc")).strip();
            if (STATUS.matcher(status).matches()) {
                rc = Integer.valueOf(status);
                break;
            }
            if (System.nanoTime() > deadline) {
                break;
            }
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ContainerError("interrupted");
            }
            delay = Math.min(delay * 2, MAX_POLL_MS);
            if (delay == MAX_POLL_MS && ++longPolls % ALIVE_EVERY == 0 && !docker.running(spec.name())) {
                throw new ContainerError("exec wrote no exit status (the daemon or the container failed): "
                        + script.substring(0, Math.min(80, script.length())));
            }
        }
        return new Exec(rc, DockerCli.text(read(tag + ".out")), DockerCli.text(read(tag + ".err")));
    }

    /** Removes the container (and its volumes); nothing when it was never started or is gone. */
    public void remove() {
        if (!started) {
            return;
        }
        try {
            docker.removeContainer(spec.name());
        } finally {
            started = false;
        }
    }

    /** {@code shlex.quote}: the argument for a POSIX shell. */
    public static String quote(String s) {
        if (!s.isEmpty() && s.chars().allMatch(c -> c < 128 && (Character.isLetterOrDigit(c) || "@%+=:,./-_".indexOf(c) >= 0))) {
            return s;
        }
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    /** {@code shlex.join}. */
    public static String join(List<String> args) {
        return String.join(" ", args.stream().map(Container::quote).toList());
    }
}
