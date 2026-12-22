package org.kendar.llm.evalrunner.docker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Tools;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The docker daemon through the docker CLI. Nothing is bind-mounted (the daemon may be remote): files go in with
 * {@code docker cp - NAME:/} (a tar on stdin) and come out with {@code docker cp NAME:PATH -}. The daemon is the
 * {@code DOCKER_HOST} of the environment given here (the eval runner's selection). Secrets reach an exec as
 * {@code -e NAME} with the value in the environment of the docker process, never on its command line.
 */
public final class DockerCli {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);
    public static final Duration PULL_TIMEOUT = Duration.ofHours(2);
    public static final Duration COPY_TIMEOUT = Duration.ofMinutes(20);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern MISSING = Pattern.compile("(?i)could not find the file|no such file|no such container:path");

    /** CPUs, memory and Docker root of the daemon ({@code docker info}). */
    public record DaemonInfo(String architecture, int ncpu, long memTotal, String root) {
    }

    /**
     * A container to create: {@code tail -f /dev/null} as root, the memory limit also as swap limit, at most 4096
     * processes.
     *
     * @param network null: {@code --network none}
     */
    public record ContainerSpec(String image, String name, String memory, double cpus, int pids, String network, Map<String, String> labels) {
    }

    private final List<String> docker;
    private final Map<String, String> env;

    /**
     * @param docker the docker command (its path, or a test double with its arguments)
     * @param env    the whole environment of the docker processes, {@code DOCKER_HOST} included
     */
    public DockerCli(List<String> docker, Map<String, String> env) {
        this.docker = List.copyOf(docker);
        this.env = Map.copyOf(withoutNulls(env));
    }

    /** The docker of the {@code PATH} of {@code env}. */
    public static DockerCli of(Map<String, String> env) {
        String exe = Tools.find("docker", env).map(Object::toString).orElseThrow(() ->
                new RunnerException(409, "missing_tool", "docker not found on the PATH (see Checks)"));
        return new DockerCli(List.of(exe), env);
    }

    private static Map<String, String> withoutNulls(Map<String, String> env) {
        Map<String, String> out = new HashMap<>();
        env.forEach((k, v) -> {
            if (k != null && v != null) {
                out.put(k, v);
            }
        });
        return out;
    }

    /** Runs {@code docker ARGS}. A timeout or a failure to start is a {@link ContainerError}. */
    public Processes.Result run(List<String> args, Map<String, String> secretEnv, Processes.Input in, Duration timeout) {
        List<String> command = new ArrayList<>(docker);
        command.addAll(args);
        Map<String, String> all = new HashMap<>(env);
        all.putAll(secretEnv);
        try {
            Processes.Result r = Processes.run(command, all, null, in, timeout);
            if (r.exit() == null) {
                throw new ContainerError("docker " + String.join(" ", args.subList(0, Math.min(2, args.size())))
                        + " did not answer within " + timeout.toSeconds() + " s");
            }
            return r;
        } catch (IOException e) {
            throw new ContainerError("docker not usable: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ContainerError("interrupted");
        }
    }

    private Processes.Result run(String... args) {
        return run(List.of(args), Map.of(), null, DEFAULT_TIMEOUT);
    }

    private static String lastLine(String text) {
        String t = text.strip();
        int nl = t.lastIndexOf('\n');
        return nl < 0 ? t : t.substring(nl + 1).strip();
    }

    // ---- the daemon

    /** {@code docker info}; a daemon that does not answer is a {@link ContainerError}. */
    public DaemonInfo info() {
        Processes.Result r = run("info", "--format", "{{json .}}");
        if (r.exit() != 0) {
            throw new ContainerError("docker daemon not usable: " + lastLine(r.errText()));
        }
        try {
            JsonNode d = JSON.readTree(r.outText());
            return new DaemonInfo(d.path("Architecture").asText(""), d.path("NCPU").asInt(0), d.path("MemTotal").asLong(0),
                    d.path("DockerRootDir").asText(""));
        } catch (IOException e) {
            throw new ContainerError("docker daemon not usable: unreadable docker info (" + e.getMessage() + ")");
        }
    }

    /** {@link #info()} of an x86_64 daemon (the benchmark images are built for x86_64 only). */
    public DaemonInfo connect() {
        DaemonInfo info = info();
        if (!List.of("x86_64", "amd64").contains(info.architecture())) {
            throw new ContainerError("daemon architecture is " + info.architecture() + ": the benchmark images are x86_64");
        }
        return info;
    }

    /** {@code min(NCPU/2, MemTotal_GB/4)}, at least 1. */
    public static int proposeWorkers(int ncpu, long memTotal) {
        return Math.max(1, Math.min(ncpu / 2, (int) (memTotal / (double) (1L << 30)) / 4));
    }

    /** Free space of the Docker root in GB, read by a short-lived alpine container; null when it cannot be read. */
    public Double freeDiskGb(String root) {
        if (root == null || root.isEmpty()) {
            return null;
        }
        try {
            Processes.Result r = run("run", "--rm", "--network", "none", "-v", root + ":/r:ro", "alpine", "df", "-Pk", "/r");
            if (r.exit() != 0) {
                return null;
            }
            String[] fields = lastLine(r.outText()).split("\\s+");
            return Long.parseLong(fields[3]) / 1024.0 / 1024.0;
        } catch (RuntimeException e) { // no alpine image, no pull, lossy output
            return null;
        }
    }

    /** {@code docker network inspect}: the network object; {@link ContainerError} when it does not exist. */
    public JsonNode network(String name) {
        Processes.Result r = run("network", "inspect", name);
        JsonNode list = null;
        if (r.exit() == 0) {
            try {
                list = JSON.readTree(r.outText());
            } catch (IOException ignored) {
                // reported below
            }
        }
        if (list == null || !list.isArray() || list.isEmpty()) {
            throw new ContainerError("docker network '" + name + "' not found: " + lastLine(r.errText()));
        }
        return list.get(0);
    }

    public void checkNetworkExists(String name) {
        network(name);
    }

    /** A real run needs a Docker network that is {@code internal} (no route out); the model endpoint is attached to it. */
    public void checkInternalNetwork(String name) {
        if (!network(name).path("Internal").asBoolean(false)) {
            throw new ContainerError("docker network '" + name + "' is not internal: the container could reach the whole internet. "
                    + "Create it with `docker network create --internal " + name + "` and attach the model endpoint (LiteLLM proxy) to it.");
        }
    }

    // ---- images

    public boolean imageExists(String image) {
        return run("image", "inspect", "--format", "{{.Id}}", image).exit() == 0;
    }

    /** Pulls {@code image}; a failure (registry, disk full) is a {@link ContainerError} with the daemon's message. */
    public void pull(String image) {
        Processes.Result r = run(List.of("pull", image), Map.of(), null, PULL_TIMEOUT);
        if (r.exit() != 0) {
            throw new ContainerError("image " + image + " cannot be pulled: " + lastLine(r.errText()));
        }
    }

    /**
     * {@code docker build -t TAG -f DOCKERFILE -}: the context is the tar on stdin (nothing of the host is sent but
     * it); {@code dockerfile} is a path inside the context. A failure is a {@link ContainerError} with the end of the log.
     */
    public void build(String tag, String dockerfile, Tar context) {
        Processes.Result r = run(List.of("build", "-t", tag, "-f", dockerfile, "-"), Map.of(), context::writeTo, PULL_TIMEOUT);
        if (r.exit() != 0) {
            String err = r.errText().strip();
            throw new ContainerError("build of " + tag + " failed: " + (err.length() > 1500 ? err.substring(err.length() - 1500) : err));
        }
    }

    /** {@code docker volume create NAME}. */
    public void createVolume(String name) {
        Processes.Result r = run("volume", "create", name);
        if (r.exit() != 0) {
            throw new ContainerError("cannot create volume " + name + ": " + lastLine(r.errText()));
        }
    }

    /** {@code docker volume rm -f NAME}, best effort. */
    public void removeVolume(String name) {
        try {
            run("volume", "rm", "-f", name);
        } catch (ContainerError ignored) {
            // cleaning up is best effort
        }
    }

    /** {@code docker rmi IMAGE}, best effort: an image in use or already gone stays or is skipped. */
    public void removeImage(String image) {
        try {
            run("rmi", image);
        } catch (ContainerError ignored) {
            // cleaning up is best effort
        }
    }

    // ---- containers

    /** {@code docker rm -f -v NAME}; a missing container is fine. */
    public void removeContainer(String name) {
        Processes.Result r = run("rm", "-f", "-v", name);
        if (r.exit() != 0 && !r.errText().toLowerCase(Locale.ROOT).contains("no such container")) {
            throw new ContainerError("cannot remove container " + name + ": " + lastLine(r.errText()));
        }
    }

    /** Creates and starts a container that idles ({@code tail -f /dev/null}). */
    public void runDetached(ContainerSpec spec) {
        List<String> args = new ArrayList<>(List.of("run", "-d", "--name", spec.name(), "--user", "root",
                "--memory", spec.memory(), "--memory-swap", spec.memory(), "--cpus", decimal(spec.cpus()),
                "--pids-limit", Integer.toString(spec.pids()), "--network", spec.network() == null ? "none" : spec.network()));
        spec.labels().forEach((k, v) -> args.addAll(List.of("--label", k + "=" + v)));
        args.addAll(List.of(spec.image(), "tail", "-f", "/dev/null"));
        Processes.Result r = run(args, Map.of(), null, DEFAULT_TIMEOUT);
        if (r.exit() != 0) {
            throw new ContainerError("cannot start " + spec.image() + ": " + lastLine(r.errText()));
        }
    }

    static String decimal(double v) {
        return new BigDecimal(Double.toString(v)).stripTrailingZeros().toPlainString();
    }

    /** Extracts {@code tar} at {@code /} of the container. */
    public void put(String container, Tar tar) {
        Processes.Result r = run(List.of("cp", "-", container + ":/"), Map.of(), tar::writeTo, COPY_TIMEOUT);
        if (r.exit() != 0) {
            throw new ContainerError("docker cp refused the files: " + lastLine(r.errText()));
        }
    }

    /** A file of the container; null when it does not exist. */
    public byte[] read(String container, String path) {
        Processes.Result r = run(List.of("cp", container + ":" + path, "-"), Map.of(), null, COPY_TIMEOUT);
        if (r.exit() != 0) {
            if (MISSING.matcher(r.errText()).find()) {
                return null;
            }
            throw new ContainerError("cannot read " + path + " of " + container + ": " + lastLine(r.errText()));
        }
        try {
            return Tar.firstFile(new ByteArrayInputStream(r.out()));
        } catch (IOException e) {
            throw new ContainerError("cannot read " + path + " of " + container + ": " + e.getMessage());
        }
    }

    /**
     * A file of the container written to {@code target} (a large one: streamed through a temporary tar next to it,
     * never held in memory); false when it does not exist or is not a file.
     */
    public boolean copyOut(String container, String path, Path target) {
        Path tmp = target.resolveSibling(target.getFileName() + ".tar.part");
        try {
            Files.createDirectories(target.toAbsolutePath().getParent());
            List<String> command = new ArrayList<>(docker);
            command.addAll(List.of("cp", container + ":" + path, "-"));
            Processes.Result r;
            try (OutputStream out = Files.newOutputStream(tmp)) {
                r = Processes.stream(command, env, null, null, out, COPY_TIMEOUT);
            }
            if (r.exit() == null) {
                throw new ContainerError("docker cp did not answer within " + COPY_TIMEOUT.toSeconds() + " s");
            }
            if (r.exit() != 0) {
                if (MISSING.matcher(r.errText()).find()) {
                    return false;
                }
                throw new ContainerError("cannot read " + path + " of " + container + ": " + lastLine(r.errText()));
            }
            try (InputStream in = Files.newInputStream(tmp)) {
                return Tar.firstFileTo(in, target);
            }
        } catch (IOException e) {
            throw new ContainerError("cannot read " + path + " of " + container + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ContainerError("interrupted");
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // a leftover temporary file
            }
        }
    }

    /** {@code docker cp NAME:PATH -}: the tar stream of a file or a folder (members under its base name). */
    public byte[] archive(String container, String path) {
        Processes.Result r = run(List.of("cp", container + ":" + path, "-"), Map.of(), null, COPY_TIMEOUT);
        if (r.exit() != 0) {
            throw new ContainerError("cannot read " + path + " of " + container + ": " + lastLine(r.errText()));
        }
        return r.out();
    }

    /**
     * Starts {@code argv} in the container and returns at once ({@code docker exec -d}). The variables of {@code env}
     * reach it by name: their values are in the environment of the docker process only.
     */
    public void execDetached(String container, String user, String workdir, Map<String, String> env, List<String> argv) {
        List<String> args = new ArrayList<>(List.of("exec", "-d", "-u", user, "-w", workdir));
        for (String name : env.keySet()) {
            args.addAll(List.of("-e", name));
        }
        args.add(container);
        args.addAll(argv);
        Processes.Result r = run(args, env, null, DEFAULT_TIMEOUT);
        if (r.exit() != 0) {
            throw new ContainerError("cannot exec in " + container + ": " + lastLine(r.errText()));
        }
    }

    /** Whether the container runs; false when it is gone. */
    public boolean running(String container) {
        Processes.Result r = run("inspect", "-f", "{{.State.Running}}", container);
        return r.exit() == 0 && "true".equals(r.outText().strip());
    }

    static String text(byte[] bytes) {
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }
}
