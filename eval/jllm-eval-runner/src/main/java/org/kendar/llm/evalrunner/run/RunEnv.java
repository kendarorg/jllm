package org.kendar.llm.evalrunner.run;

import org.kendar.llm.evalrunner.docker.Processes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Run parameters shared by the runners: the jar, the jllm commit, the prices, the java of the host. */
public final class RunEnv {

    private RunEnv() {
    }

    /** {@code JLLM_CLI_JAR} when set, else the newest {@code jllm-cli/target/jllm-cli-*-jllm.jar} of the checkout. */
    public static Path findJar(Path repo, Map<String, String> env) throws IOException {
        String explicit = env.get("JLLM_CLI_JAR");
        if (explicit != null && !explicit.isEmpty()) {
            Path p = Path.of(explicit);
            if (!Files.isRegularFile(p)) {
                throw new IOException("JLLM_CLI_JAR points to a missing file: " + p);
            }
            return p;
        }
        Path target = repo.resolve("jllm-cli").resolve("target");
        if (Files.isDirectory(target)) {
            try (Stream<Path> list = Files.list(target)) {
                List<Path> jars = list.filter(p -> {
                    String n = p.getFileName().toString();
                    return n.startsWith("jllm-cli-") && n.endsWith("-jllm.jar") && Files.isRegularFile(p);
                }).sorted(Comparator.comparing(RunEnv::modified)).toList();
                if (!jars.isEmpty()) {
                    return jars.get(jars.size() - 1);
                }
            }
        }
        throw new IOException("no jllm-cli-*-jllm.jar in " + target + ": build it (mvn -pl jllm-cli -am package) or set JLLM_CLI_JAR");
    }

    private static long modified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    /** HEAD of the checkout, with {@code -dirty} when tracked files changed; {@code unknown} without git. */
    public static String gitCommit(Path repo, Map<String, String> env) {
        try {
            Processes.Result head = Processes.run(List.of("git", "rev-parse", "HEAD"), env, repo, null, Duration.ofMinutes(1));
            Processes.Result dirty = Processes.run(List.of("git", "status", "--porcelain", "--untracked-files=no"), env, repo, null,
                    Duration.ofMinutes(2));
            if (head.exit() == null || head.exit() != 0 || dirty.exit() == null || dirty.exit() != 0) {
                return "unknown";
            }
            return head.outText().strip() + (dirty.outText().strip().isEmpty() ? "" : "-dirty");
        } catch (IOException e) {
            return "unknown";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "unknown";
        }
    }

    /** {@code PRICE_INPUT}, {@code PRICE_OUTPUT}, {@code PRICE_CACHE_READ}, {@code PRICE_CACHE_WRITE} (USD per million tokens). */
    public static Map<String, Double> pricing(Map<String, String> env) {
        Map<String, Double> out = new LinkedHashMap<>();
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("PRICE_INPUT", "input");
        vars.put("PRICE_OUTPUT", "output");
        vars.put("PRICE_CACHE_READ", "cache-read");
        vars.put("PRICE_CACHE_WRITE", "cache-write");
        vars.forEach((var, key) -> {
            String v = env.getOrDefault(var, "").strip();
            if (!v.isEmpty()) {
                out.put(key, Double.valueOf(v));
            }
        });
        return out;
    }

    /** The java of {@code JAVA_HOME}, else {@code java} of the PATH. */
    public static String javaExe(Map<String, String> env) {
        String home = env.get("JAVA_HOME");
        if (home != null && !home.isEmpty()) {
            for (String name : List.of("java.exe", "java")) {
                Path p = Path.of(home, "bin", name);
                if (Files.isRegularFile(p)) {
                    return p.toString();
                }
            }
        }
        return "java";
    }
}
