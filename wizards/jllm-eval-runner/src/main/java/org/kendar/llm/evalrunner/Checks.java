package org.kendar.llm.evalrunner;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** What the benches need on this machine: uv, Maven, a Docker daemon and the jllm-cli jar. */
public final class Checks {

    public record Check(String id, String label, boolean ok, String detail, String fix) {
    }

    private static final long TIMEOUT_SECONDS = 20;

    private final Workspace workspace;

    public Checks(Workspace workspace) {
        this.workspace = workspace;
    }

    /** Every check, with the environment the jobs get. */
    public Map<String, Check> all(Map<String, String> env) {
        return only(List.of("uv", "mvn", "docker", "cliJar"), env);
    }

    /** The named checks, run in parallel: an unreachable Docker host takes the whole timeout. */
    public Map<String, Check> only(List<String> ids, Map<String, String> env) {
        Map<String, Supplier<Check>> known = Map.of(
                "uv", () -> uv(env), "mvn", () -> mvn(env),
                "docker", () -> docker(env), "cliJar", () -> cliJar(env));
        List<CompletableFuture<Check>> running = ids.stream().filter(known::containsKey)
                .map(id -> CompletableFuture.supplyAsync(known.get(id))).toList();
        Map<String, Check> out = new LinkedHashMap<>();
        running.forEach(f -> {
            Check check = f.join();
            out.put(check.id(), check);
        });
        return out;
    }

    Check uv(Map<String, String> env) {
        Optional<Path> uv = Tools.find("uv", env);
        if (uv.isEmpty()) {
            return new Check("uv", "uv", false, "uv not found on the PATH",
                    "Install uv: https://docs.astral.sh/uv/getting-started/installation/");
        }
        Result result = run(List.of(uv.get().toString(), "--version"), env);
        return new Check("uv", "uv", result.ok(), result.ok() ? result.firstLine() : result.output(), null);
    }

    Check mvn(Map<String, String> env) {
        return Tools.find("mvn", env)
                .map(p -> new Check("mvn", "Maven", true, p + " (JAVA_HOME " + Tools.javaHome() + ")", null))
                .orElseGet(() -> new Check("mvn", "Maven", false, "mvn not found on the PATH", "Install Maven 3.9+"));
    }

    Check docker(Map<String, String> env) {
        Optional<Path> docker = Tools.find("docker", env);
        if (docker.isEmpty()) {
            return new Check("docker", "Docker", false, "docker CLI not found on the PATH",
                    "Install the Docker CLI; a remote daemon is set with DOCKER_HOST in Environment");
        }
        DockerHost.Selection host;
        try {
            host = DockerHost.select(env);
        } catch (DockerHost.NotReachable e) {
            return new Check("docker", "Docker", false, e.getMessage(), "Start the daemon, or set DOCKER_HOST in Environment");
        }
        Map<String, String> withHost = new LinkedHashMap<>(env);
        withHost.put("DOCKER_HOST", host.host());
        Result result = run(List.of(docker.get().toString(), "info", "--format",
                "{{.ServerVersion}}|{{.Architecture}}|{{.NCPU}}|{{.MemTotal}}"), withHost);
        String where = host.host() + (host.skipped().isEmpty() ? "" : " (" + String.join("; ", host.skipped()) + ")");
        if (!result.ok()) {
            return new Check("docker", "Docker", false, where + ": " + result.output(),
                    "Start the daemon, or set DOCKER_HOST in Environment");
        }
        String[] parts = result.firstLine().split("\\|");
        if (parts.length < 4) {
            return new Check("docker", "Docker", false, where + ": unexpected answer " + result.firstLine(), null);
        }
        boolean x86 = "x86_64".equals(parts[1]) || "amd64".equals(parts[1]);
        long memGb = parseLong(parts[3]) / (1024L * 1024 * 1024);
        long cpus = parseLong(parts[2]);
        String detail = where + ": Docker " + parts[0] + ", " + parts[1] + ", " + cpus + " CPUs, " + memGb
                + " GB; suggested workers " + Math.max(1, Math.min(cpus / 2, memGb / 4));
        return new Check("docker", "Docker", x86, detail, x86 ? null : "The benchmark images are x86_64 only");
    }

    Check cliJar(Map<String, String> env) {
        String set = env.get("JLLM_CLI_JAR");
        if (set != null && !set.isBlank()) {
            boolean ok = Files.isRegularFile(Path.of(set));
            return new Check("cliJar", "jllm-cli jar", ok, "JLLM_CLI_JAR=" + set + (ok ? "" : " (missing)"),
                    ok ? null : "Fix JLLM_CLI_JAR in Environment, or clear it to use the built jar");
        }
        return cliJarPath()
                .map(p -> new Check("cliJar", "jllm-cli jar", true, workspace.relative(p), null))
                .orElseGet(() -> new Check("cliJar", "jllm-cli jar", false, "jllm-cli/target/jllm-cli-*-jllm.jar not built",
                        "Build it (button below): mvn -pl jllm-cli -am package -DskipTests"));
    }

    /** The newest {@code jllm-cli-*-jllm.jar} of {@code jllm-cli/target}. */
    public Optional<Path> cliJarPath() {
        Path target = workspace.resolve("jllm-cli/target");
        if (!Files.isDirectory(target)) {
            return Optional.empty();
        }
        try (Stream<Path> list = Files.list(target)) {
            return list.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("jllm-cli-") && n.endsWith("-jllm.jar");
            }).max(Comparator.comparing(p -> p.toFile().lastModified()));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private record Result(boolean ok, String output) {
        String firstLine() {
            return output.lines().findFirst().orElse("").strip();
        }
    }

    private Result run(List<String> command, Map<String, String> env) {
        try {
            ProcessBuilder builder = new ProcessBuilder(new ArrayList<>(command))
                    .directory(workspace.root().toFile())
                    .redirectErrorStream(true);
            builder.environment().putAll(env);
            Process process = builder.start();
            process.getOutputStream().close();
            byte[] out;
            boolean[] killed = new boolean[1];
            try (InputStream in = process.getInputStream()) {
                out = readWithTimeout(process, in, killed);
            }
            if (killed[0] || !process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result(false, "no answer in " + TIMEOUT_SECONDS + " s");
            }
            String text = new String(out, StandardCharsets.UTF_8).strip();
            return new Result(process.exitValue() == 0, text.isEmpty() ? "exit code " + process.exitValue() : text);
        } catch (IOException e) {
            return new Result(false, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, "interrupted");
        }
    }

    /** Reads the output; a process that does not end in time is killed, which ends the read. */
    private static byte[] readWithTimeout(Process process, InputStream in, boolean[] killed) throws IOException {
        Thread killer = new Thread(() -> {
            try {
                if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    killed[0] = true;
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        killer.setDaemon(true);
        killer.start();
        byte[] all = in.readNBytes(64 * 1024);
        killer.interrupt();
        return all;
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
