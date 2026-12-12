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
import java.util.concurrent.TimeUnit;

/**
 * The sandbox image of the real-Docker ITs. The name comes from {@code -Djllm.dockerjs.image}, then the environment
 * variable {@code JLLM_DOCKERJS_IMAGE}, then {@value #DEFAULT_IMAGE}. When the daemon of {@link DockerEndpoints} does not
 * have it, it is built once per JVM from {@code docker/sandbox} (native image, several minutes). Call only after the
 * daemon is known to answer ({@code @RequiresDocker}).
 */
final class DockerJsImage {

    static final String DEFAULT_IMAGE = "jllm-sandbox:jsrunner-test";
    private static final long BUILD_MINUTES = 30;
    private static String ready;

    private DockerJsImage() {
    }

    static String name() {
        String p = System.getProperty("jllm.dockerjs.image");
        if (p != null && !p.isBlank()) return p.strip();
        String e = System.getenv("JLLM_DOCKERJS_IMAGE");
        return e != null && !e.isBlank() ? e.strip() : DEFAULT_IMAGE;
    }

    /** The image name, built first when the daemon does not have it. */
    static synchronized String ensure() {
        if (ready != null) return ready;
        String image = name();
        if (docker(List.of("image", "inspect", image), false) != 0) {
            Path context = contextDir();
            System.out.println("[DockerJsImage] building " + image + " from " + context + " (can take minutes)");
            int rc = docker(List.of("build", "-t", image, context.toString()), true);
            if (rc != 0) throw new IllegalStateException("docker build of " + image + " failed with exit code " + rc);
        }
        ready = image;
        return image;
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

    private static int docker(List<String> args, boolean log) {
        List<String> argv = new ArrayList<>(List.of("docker"));
        argv.addAll(DockerEndpoints.require().cliArgs());
        argv.addAll(args);
        try {
            Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) if (log) System.out.println("[docker build] " + line);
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
