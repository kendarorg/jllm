package org.kendar.llm.harness.sandbox;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessRunTest {

    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");

    /** A command that starts a long background process, prints its pid and exits at once. */
    private static ProcessBuilder backgroundChild() {
        List<String> cmd = WINDOWS
                ? List.of("powershell", "-NoProfile", "-Command",
                "(Start-Process -FilePath ping -ArgumentList '-n','60','127.0.0.1' -WindowStyle Hidden -PassThru).Id")
                : List.of("sh", "-c", "sleep 60 >/dev/null 2>&1 & echo $!; sleep 0.5");
        return new ProcessBuilder(cmd).redirectErrorStream(true);
    }

    private static void assertGone(long pid) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) Thread.sleep(100);
            else return;
        }
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        throw new AssertionError("background process " + pid + " survived the command");
    }

    @Test
    void aBackgroundChildDoesNotOutliveTheCommand() throws Exception {
        ExecutionResult r = ProcessRun.run(backgroundChild(), Duration.ofSeconds(60), 0);
        assertFalse(r.timedOut(), r.stdout());
        assertEquals(0, r.exitCode(), r.stdout());
        String out = r.stdout().strip();
        long pid = Long.parseLong(out.substring(out.lastIndexOf('\n') + 1).strip());
        assertTrue(pid > 0);
        assertGone(pid);
    }
}
