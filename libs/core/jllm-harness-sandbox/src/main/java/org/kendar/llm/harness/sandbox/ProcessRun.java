package org.kendar.llm.harness.sandbox;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Runs a prepared process to completion or timeout, capturing the tail of its output ({@link TailCapture}). A command
 * is one unit: when it ends (exit, timeout or cancel) every process it started is killed, background ones included.
 */
final class ProcessRun {

    /** Bytes of command output kept in memory; the complete output goes to a log file beyond this. */
    static final int CAPTURE_LIMIT = 50 * 1024;

    /**
     * How long the output is still read after the command exited. A background child that inherited the output pipe
     * keeps it open: past this the result is returned with the output read so far (the child is killed).
     */
    static final Duration READER_GRACE = Duration.ofSeconds(2);

    /** How often the processes of a running command are collected (see {@link Tree}). */
    static final long TREE_POLL_MILLIS = 100;

    private static final Path PROC = Path.of("/proc");

    /** Linux: {@code setsid}, which starts the command as the leader of a session of its own; null elsewhere. */
    static final String SETSID = findSetsid();

    private ProcessRun() {
    }

    private static String findSetsid() {
        if (!Files.isDirectory(PROC.resolve("self"))) return null;
        for (String p : List.of("/usr/bin/setsid", "/bin/setsid")) if (Files.isExecutable(Path.of(p))) return p;
        return null;
    }

    static ExecutionResult run(ProcessBuilder pb, Duration timeout, long logLimit) {
        Process p = null;
        Tree tree = null;
        TailCapture capture = new TailCapture(CAPTURE_LIMIT, logLimit);
        if (SETSID != null) { // the pid stays the same: setsid execs the command
            List<String> cmd = new ArrayList<>(pb.command());
            cmd.add(0, SETSID);
            pb.command(cmd);
        }
        try {
            p = pb.start();
            tree = new Tree(p.toHandle(), SETSID != null);
            p.getOutputStream().close();
            InputStream stdout = p.getInputStream();
            CompletableFuture<TailCapture> out = capture.start(stdout);
            boolean finished = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            // done or timed out: what the command left behind (background children) goes with it
            tree.kill();
            if (!finished) p.waitFor(5, TimeUnit.SECONDS);
            capture.await(out, stdout, finished ? READER_GRACE : Duration.ofSeconds(5));
            return new ExecutionResult(capture.text(), "", finished ? p.exitValue() : -1, !finished,
                    capture.omittedLines(), capture.log());
        } catch (InterruptedException e) {
            if (tree != null) tree.kill(); // cancelled: do not leave the command running
            capture.detach();
            Thread.currentThread().interrupt();
            return new ExecutionResult("", "Interrupted", -1, false);
        } catch (Exception e) { // boundary: sandbox boundary: detach, report the failure
            if (tree != null) tree.kill();
            capture.detach();
            return new ExecutionResult("", "Execution failed: " + e.getMessage(), -1, false);
        } finally {
            if (tree != null) tree.close();
        }
    }

    /**
     * The processes a command started. On Linux the command leads a session of its own ({@code setsid}), and every
     * process of that session is found through {@code /proc}, wherever it was re-parented (only one that calls
     * {@code setsid} itself leaves it). Elsewhere the descendants of the shell are collected while it runs and those of
     * every collected process at the end: Windows keeps the parent id of an orphan, macOS re-parents it to launchd, so
     * there a child started and orphaned within one poll interval can escape (the Docker sandbox, which removes the
     * whole container, has no such gap). {@link ProcessHandle} carries the start time, so a reused pid is never killed.
     */
    static final class Tree implements AutoCloseable {
        private final ProcessHandle root;
        private final boolean session;
        private final Set<ProcessHandle> seen = ConcurrentHashMap.newKeySet();
        private final Thread poller;

        Tree(ProcessHandle root, boolean session) {
            this.root = root;
            this.session = session;
            this.poller = Thread.ofVirtual().name("process-tree-" + root.pid()).start(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        collect();
                        Thread.sleep(TREE_POLL_MILLIS);
                    }
                } catch (InterruptedException e) { // closed
                    Thread.currentThread().interrupt();
                }
            });
        }

        private void collect() {
            root.descendants().forEach(seen::add);
            for (ProcessHandle h : List.copyOf(seen)) {
                if (h.isAlive()) h.descendants().forEach(seen::add);
            }
        }

        /** Linux: the processes of the command's session (its id is the pid of the command). */
        private void collectSession() {
            if (!session) return;
            long sid = root.pid();
            ProcessHandle.allProcesses().forEach(h -> {
                if (h.pid() == sid || seen.contains(h)) return;
                if (sessionOf(h.pid()) == sid) seen.add(h);
            });
        }

        /** Field 6 of {@code /proc/<pid>/stat}, after the command name (which may hold spaces and parentheses). */
        static long sessionOf(long pid) {
            try {
                String stat = new String(Files.readAllBytes(PROC.resolve(Long.toString(pid)).resolve("stat")),
                        StandardCharsets.UTF_8);
                String[] f = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
                return Long.parseLong(f[3]); // state ppid pgrp session
            } catch (IOException | RuntimeException e) { // gone, or not readable
                return -1;
            }
        }

        /** Kills every process of the command still alive; a few rounds catch what was forked while killing. */
        void kill() {
            for (int round = 0; round < 3; round++) {
                collect();
                collectSession();
                List<ProcessHandle> alive = new ArrayList<>(seen);
                alive.removeIf(h -> !h.isAlive());
                if (alive.isEmpty() && !root.isAlive()) return;
                alive.forEach(ProcessHandle::destroyForcibly);
                root.destroyForcibly();
            }
        }

        @Override
        public void close() {
            poller.interrupt();
        }
    }
}
