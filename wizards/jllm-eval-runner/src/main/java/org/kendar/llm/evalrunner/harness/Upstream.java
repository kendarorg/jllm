package org.kendar.llm.evalrunner.harness;

import org.kendar.llm.evalrunner.docker.Processes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The checkout of Qihoo360/harness-bench the runs use: {@code .downloaded-libs/harness-bench} of the jllm checkout
 * (git-ignored), cloned with the git CLI at the commit pinned in {@code eval/jllm-harness-bench/UPSTREAM} when missing,
 * never modified afterwards.
 *
 * @param repo   the upstream repository URL
 * @param commit the pinned commit
 */
public record Upstream(String repo, String commit) {

    public static final String PIN_FILE = "eval/jllm-harness-bench/UPSTREAM";
    public static final String CHECKOUT = ".downloaded-libs/harness-bench";

    /** The pin of {@code UPSTREAM} ({@code repo: URL}, {@code commit: SHA}). */
    public static Upstream pinned(Path jllmRepo) throws IOException {
        String repo = null;
        String commit = null;
        for (String line : Files.readAllLines(jllmRepo.resolve(PIN_FILE), StandardCharsets.UTF_8)) {
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            if ("repo".equals(key)) {
                repo = value;
            } else if ("commit".equals(key)) {
                commit = value;
            }
        }
        if (repo == null || commit == null) {
            throw new IOException(PIN_FILE + " names no repo and commit");
        }
        return new Upstream(repo, commit);
    }

    public static Path checkout(Path jllmRepo) {
        return jllmRepo.resolve(CHECKOUT);
    }

    /** The checkout, cloned at the pinned commit when it is missing; a checkout at another commit is used as it is (logged). */
    public static Path ensure(Path jllmRepo, Map<String, String> env, Consumer<String> log) throws IOException, InterruptedException {
        Path dir = checkout(jllmRepo);
        Upstream pin = pinned(jllmRepo);
        if (!Files.isDirectory(dir.resolve("catalog"))) {
            log.accept("cloning " + pin.repo() + " at " + pin.commit() + " into " + CHECKOUT);
            Files.createDirectories(dir.getParent());
            git(env, dir.getParent(), "clone", "--quiet", "--no-checkout", pin.repo(), dir.getFileName().toString());
            git(env, dir, "checkout", "--quiet", pin.commit());
        }
        try {
            String head = commit(dir, env);
            if (!head.equals(pin.commit())) {
                log.accept("WARNING: " + CHECKOUT + " is at " + head + ", not at the pinned " + pin.commit());
            }
        } catch (IOException e) {
            log.accept("WARNING: the commit of " + CHECKOUT + " is unknown (" + e.getMessage() + ")");
        }
        return dir;
    }

    /** {@code git rev-parse HEAD} of a checkout. */
    public static String commit(Path dir, Map<String, String> env) throws IOException, InterruptedException {
        return git(env, dir, "rev-parse", "HEAD").strip();
    }

    private static String git(Map<String, String> env, Path dir, String... args) throws IOException, InterruptedException {
        List<String> command = new java.util.ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(List.of(args));
        Processes.Result r = Processes.run(command, env, null, null, Duration.ofMinutes(30));
        if (r.exit() == null || r.exit() != 0) {
            throw new IOException("git " + String.join(" ", args) + " failed: " + r.errText().strip());
        }
        return r.outText();
    }
}
