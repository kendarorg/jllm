package org.kendar.llm.dockerjs;

import org.kendar.llm.harness.testsupport.docker.DockerEndpoints;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The sandbox image of the real-Docker ITs. The name comes from {@code -Djllm.dockerjs.image}, then the environment
 * variable {@code JLLM_DOCKERJS_IMAGE}, then {@value #DEFAULT_IMAGE} ({@value #DEFAULT_IMAGE}{@code -jvm} for the JVM
 * runner). When the daemon of {@link DockerEndpoints} does not have it, it is built once per JVM from
 * {@code docker/sandbox} (several minutes).
 * <p>
 * The runner variant ({@code JSRUNNER} build argument) comes from {@code -Djllm.dockerjs.runner}, then
 * {@code JLLM_DOCKERJS_RUNNER} ({@code native} or {@code jvm}); without either it is {@code native}, unless the daemon
 * runs on an x86-64 CPU below x86-64-v3, where the GraalVM builder image does not start: then {@code jvm}.
 * Call only after the daemon is known to answer ({@code @RequiresDocker}).
 */
final class DockerJsImage {

    static final String DEFAULT_IMAGE = "jllm-sandbox:jsrunner-test";
    private static final long BUILD_MINUTES = 30;
    /** CPU flags that x86-64-v3 adds and the GraalVM builder image needs (glibc checks them at start). */
    private static final Set<String> X86_64_V3 = Set.of("avx", "avx2", "bmi1", "bmi2", "f16c", "fma", "movbe", "xsave");
    private static String ready;

    private DockerJsImage() {
    }

    static String name(String runner) {
        String p = System.getProperty("jllm.dockerjs.image");
        if (p != null && !p.isBlank()) return p.strip();
        String e = System.getenv("JLLM_DOCKERJS_IMAGE");
        if (e != null && !e.isBlank()) return e.strip();
        return "jvm".equals(runner) ? DEFAULT_IMAGE + "-jvm" : DEFAULT_IMAGE;
    }

    /** The image name, built first when the daemon does not have it. */
    static synchronized String ensure() {
        if (ready != null) return ready;
        String runner = runner();
        String image = name(runner);
        if (docker(List.of("image", "inspect", image), false, null) != 0) {
            Path context = contextDir();
            System.out.println("[DockerJsImage] building " + image + " (" + runner + " runner) from " + context
                    + " (can take minutes)");
            int rc = docker(List.of("build", "--build-arg", "JSRUNNER=" + runner, "-t", image, context.toString()),
                    true, null);
            if (rc != 0) throw new IllegalStateException("docker build of " + image + " failed with exit code " + rc);
        }
        ready = image;
        return image;
    }

    static String runner() {
        String p = System.getProperty("jllm.dockerjs.runner");
        if (p == null || p.isBlank()) p = System.getenv("JLLM_DOCKERJS_RUNNER");
        if (p != null && !p.isBlank()) {
            String r = p.strip().toLowerCase(Locale.ROOT);
            if (!r.equals("native") && !r.equals("jvm")) {
                throw new IllegalStateException("jllm.dockerjs.runner must be native or jvm, not " + p);
            }
            return r;
        }
        return x86BelowV3() ? "jvm" : "native";
    }

    /** True when the daemon's CPU is x86-64 and lacks a flag of x86-64-v3 (read from /proc/cpuinfo of a container). */
    private static boolean x86BelowV3() {
        StringBuilder arch = new StringBuilder();
        if (docker(List.of("info", "--format", "{{.Architecture}}"), false, arch) != 0) return false;
        String a = arch.toString().strip();
        if (!a.equals("x86_64") && !a.equals("amd64")) return false;
        StringBuilder flags = new StringBuilder();
        // the python base of the sandbox image: pulled for the build anyway
        if (docker(List.of("run", "--rm", "--network", "none", "--entrypoint", "grep", pythonBase(), "-m1", "^flags",
                "/proc/cpuinfo"), false, flags) != 0) {
            return false;
        }
        Set<String> have = Set.of(flags.toString().replaceFirst("^[^:]*:", "").strip().split("\\s+"));
        boolean below = !have.containsAll(X86_64_V3);
        if (below) System.out.println("[DockerJsImage] the Docker host CPU is below x86-64-v3: JVM runner");
        return below;
    }

    private static String pythonBase() {
        try {
            for (String line : Files.readAllLines(contextDir().resolve("Dockerfile"), StandardCharsets.UTF_8)) {
                if (line.startsWith("FROM python:")) return line.substring("FROM ".length()).strip();
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read docker/sandbox/Dockerfile: " + e.getMessage(), e);
        }
        throw new IllegalStateException("no python base in docker/sandbox/Dockerfile");
    }

    private static Path contextDir() {
        Path p = Paths.get("").toAbsolutePath();
        while (p != null) {
            Path c = p.resolve("docker").resolve("sandbox");
            if (Files.isRegularFile(c.resolve("Dockerfile"))) return c;
            p = p.getParent();
        }
        throw new IllegalStateException("docker/sandbox not found above " + Paths.get("").toAbsolutePath());
    }

    private static int docker(List<String> args, boolean log, StringBuilder out) {
        List<String> argv = new ArrayList<>(List.of("docker"));
        argv.addAll(DockerEndpoints.require().cliArgs());
        argv.addAll(args);
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            if (out == null) pb.redirectErrorStream(true);
            else pb.redirectError(ProcessBuilder.Redirect.DISCARD); // only stdout is the answer
            Process p = pb.start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (log) System.out.println("[docker build] " + line);
                    if (out != null) out.append(line).append('\n');
                }
            }
            if (!p.waitFor(BUILD_MINUTES, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                return -1;
            }
            return p.exitValue();
        } catch (IOException e) {
            throw new IllegalStateException("docker could not be run: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }
}
