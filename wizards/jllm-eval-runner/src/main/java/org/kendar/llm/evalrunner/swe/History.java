package org.kendar.llm.evalrunner.swe;

import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.docker.Processes;
import org.kendar.llm.evalrunner.report.PyFmt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Repository state before and after the agent: history strip, history check and the patch. Everything works through a
 * {@link Git} (stdout of {@code git ARGS}, a {@link RuntimeException} on failure), so the same code runs on a host
 * checkout (fake smoke runs) and inside the instance container.
 */
public final class History {

    /** {@code git ARGS} in the repository: its stdout; a RuntimeException when it fails. */
    @FunctionalInterface
    public interface Git {
        String run(String... args);
    }

    /** Never part of a prediction: jllm's own state and what builds and test runs leave behind. */
    public static final List<String> EXCLUDED = List.of(".jllm/**", "**/__pycache__/**", "**/*.pyc", "**/.pytest_cache/**",
            "**/*.egg-info/**", "build/**", "dist/**", ".tox/**", ".venv/**");
    public static final List<String> PATHSPEC = Stream.concat(Stream.of("."),
            EXCLUDED.stream().map(p -> ":(exclude,glob)" + p)).toList();
    /** The SWE-bench instance images end with this commit on top of {@code base_commit} (setup changes, usually none). */
    public static final String SETUP_COMMIT_SUBJECT = "SWE-bench";

    private History() {
    }

    /** git of a host checkout ({@code core.autocrlf=false}). */
    public static Git hostGit(Path cwd, Map<String, String> env) {
        return args -> {
            List<String> command = new ArrayList<>(List.of("git", "-c", "core.autocrlf=false"));
            command.addAll(Arrays.asList(args));
            try {
                Processes.Result r = Processes.run(command, env, cwd, null, Duration.ofMinutes(15));
                if (r.exit() == null || r.exit() != 0) {
                    throw new IllegalStateException("git " + String.join(" ", args) + " failed in " + cwd + ": " + r.errText().strip());
                }
                return r.outText();
            } catch (IOException e) {
                throw new IllegalStateException("git " + String.join(" ", args) + " failed in " + cwd + ": " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
        };
    }

    /**
     * git of {@code /testbed} in the container, as root: {@code git -c safe.directory=* -C /testbed ARGS} (the agent's user
     * owns the folder during and after its run).
     */
    public static Git containerGit(Container c, String repoDir) {
        return args -> {
            Exec r = c.sh("git -c safe.directory='*' -C " + repoDir + " " + Container.join(Arrays.asList(args)), Duration.ofSeconds(900));
            if (r.rc() == null || r.rc() != 0) {
                String err = r.err().strip();
                throw new IllegalStateException("git " + String.join(" ", args) + " failed (" + (r.rc() == null ? "None" : r.rc())
                        + "): " + err.substring(0, Math.min(500, err.length())));
            }
            return r.out();
        };
    }

    /** Host checkout of {@code baseCommit} only ({@code git init} + {@code git fetch --depth 1}; no remote, no other history); the patch anchor. */
    public static String prepare(Git git, String source, String baseCommit, Path dest) throws IOException {
        if (Files.isDirectory(dest)) {
            try (Stream<Path> s = Files.list(dest)) {
                if (s.findAny().isPresent()) {
                    throw new IOException("workdir not empty: " + dest);
                }
            }
        }
        Files.createDirectories(dest);
        git.run("init", "--quiet");
        git.run("fetch", "--quiet", "--depth", "1", source, baseCommit);
        git.run("checkout", "--quiet", "--detach", "FETCH_HEAD");
        String anchor = strip(git);
        check(git, baseCommit);
        return anchor;
    }

    static List<String> refs(Git git) {
        return PyFmt.splitLines(git.run("for-each-ref", "--format=%(refname)")).stream().filter(r -> !r.isBlank()).toList();
    }

    private static List<String> words(String s) {
        String t = s.strip();
        return t.isEmpty() ? List.of() : Arrays.asList(t.split("\\s+"));
    }

    /**
     * Leaves one local branch at the current HEAD and nothing else reachable; returns that commit. Removes every remote
     * and every ref, points a new branch {@code jllm-base} at HEAD, expires the reflog and prunes everything unreachable.
     */
    public static String strip(Git git) {
        String anchor = git.run("rev-parse", "HEAD").strip();
        for (String remote : words(git.run("remote"))) {
            git.run("remote", "remove", remote);
        }
        for (String ref : refs(git)) {
            git.run("update-ref", "-d", ref);
        }
        git.run("update-ref", "refs/heads/jllm-base", anchor);
        git.run("symbolic-ref", "HEAD", "refs/heads/jllm-base");
        git.run("reflog", "expire", "--expire=now", "--all");
        git.run("gc", "--prune=now", "--quiet");
        return anchor;
    }

    /**
     * Checks of the history after {@link #strip}; empty when clean. {@code aheadSubjects}: the subjects of the commits
     * between {@code base_commit} and HEAD: none, or the one setup commit of the instance image.
     */
    public static List<String> problems(String revAll, String revHead, List<String> aheadSubjects) {
        List<String> out = new ArrayList<>();
        Set<String> all = new HashSet<>(words(revAll));
        Set<String> head = new HashSet<>(words(revHead));
        if (!all.equals(head)) {
            Set<String> extra = new TreeSet<>(all);
            extra.removeAll(head);
            out.add(extra.size() + " commit(s) reachable that HEAD does not contain");
        }
        if (aheadSubjects.size() > 1 || aheadSubjects.stream().anyMatch(s -> !s.strip().equals(SETUP_COMMIT_SUBJECT))) {
            out.add("HEAD is not base_commit nor its setup commit: " + String.join("; ", aheadSubjects.subList(0, Math.min(3, aheadSubjects.size()))));
        }
        return out;
    }

    /** Fails (the caller reports {@code setup_failed}) when anything after {@code baseCommit} is reachable. */
    public static void check(Git git, String baseCommit) {
        List<String> ahead = PyFmt.splitLines(git.run("log", "--format=%s", baseCommit + "..HEAD"));
        List<String> problems = problems(git.run("rev-list", "--all"), git.run("rev-list", "HEAD"), ahead);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("history not clean: " + String.join("; ", problems));
        }
    }

    /** Everything changed against {@code anchor}, new files included, without the excluded paths. */
    public static String diff(Git git, String anchor) {
        // `add` takes no exclude pathspecs: git refuses them when one names an ignored folder (build/). The exclusions
        // apply to the diff, so excluded files may sit in the index but never in the patch.
        git.run("add", "-A", "--", ".");
        List<String> args = new ArrayList<>(List.of("diff", "--cached", "--binary", anchor, "--"));
        args.addAll(PATHSPEC);
        return git.run(args.toArray(String[]::new));
    }

    /** (bytes, files) of a patch. */
    public static long[] patchStats(String patch) {
        long files = PyFmt.splitLines(patch).stream().filter(l -> l.startsWith("diff --git ")).count();
        return new long[]{patch.getBytes(StandardCharsets.UTF_8).length, files};
    }
}
