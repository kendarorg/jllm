package org.kendar.llm.harness.sandbox.testing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.sandbox.ExecutionResult;
import org.kendar.llm.harness.sandbox.SandboxExecutor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every executor that runs real commands does the same way: exit codes, merged stderr, timeouts, a work
 * directory per chat under its location, and a refused chat id that would escape it. A runner's test extends it and
 * builds an executor whose location is {@code base}.
 */
public abstract class SandboxExecutorContract {

    protected static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");

    @TempDir
    protected Path base;

    protected SandboxExecutor executor;

    /** An executor whose {@link SandboxExecutor#location()} is {@code base}. */
    protected abstract SandboxExecutor newExecutor(Path base);

    @BeforeEach
    void createExecutor() {
        executor = newExecutor(base);
    }

    protected static String sleepCommand(int seconds) {
        return WINDOWS ? "ping -n " + (seconds + 1) + " 127.0.0.1 > nul" : "sleep " + seconds;
    }

    @Test
    void locationHoldsTheChatDirs() {
        assertEquals(base.toAbsolutePath().normalize(), executor.location());
        assertEquals(executor.location(), executor.workDir("c1").getParent());
    }

    @Test
    void capturesOutputAndExitCode() {
        ExecutionResult ok = executor.execute("c1", "echo hello", Duration.ofSeconds(10));
        assertEquals(0, ok.exitCode());
        assertFalse(ok.timedOut());
        assertTrue(ok.stdout().contains("hello"));

        ExecutionResult bad = executor.execute("c1", WINDOWS ? "echo oops 1>&2 & exit 3" : "echo oops >&2; exit 3",
                Duration.ofSeconds(10));
        assertEquals(3, bad.exitCode());
        assertTrue(bad.stdout().contains("oops"), "stderr is merged into stdout");
    }

    @Test
    void timeoutKillsTheCommandAndReportsIt() {
        long t0 = System.currentTimeMillis();
        ExecutionResult r = executor.execute("c1", sleepCommand(30), Duration.ofSeconds(1));
        long took = System.currentTimeMillis() - t0;
        assertTrue(r.timedOut());
        assertEquals(-1, r.exitCode());
        assertTrue(took < 15_000, "must not wait for the 30s command, took " + took);
    }

    @Test
    void chatsHaveTheirOwnWorkDir() throws Exception {
        executor.execute("chatA", WINDOWS ? "echo A> a.txt" : "echo A > a.txt", Duration.ofSeconds(10));
        Path a = executor.workDir("chatA");
        Path b = executor.workDir("chatB");
        assertNotEquals(a, b);
        assertTrue(Files.exists(a.resolve("a.txt")));
        assertFalse(Files.exists(b.resolve("a.txt")));
    }

    @Test
    void refusesAChatIdThatEscapesTheLocation() {
        assertThrows(IllegalArgumentException.class, () -> executor.workDir(".."));
        assertThrows(IllegalArgumentException.class, () -> executor.workDir("a/../../b"));
    }
}
