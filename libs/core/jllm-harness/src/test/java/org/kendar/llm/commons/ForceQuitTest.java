package org.kendar.llm.commons;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ForceQuitTest {

    /** A process whose shutdown never ends by itself. */
    public static final class Stuck {
        public static void main(String[] args) throws Exception {
            var hookRuns = new java.util.concurrent.CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                hookRuns.countDown();
                try {
                    Thread.sleep(Long.MAX_VALUE);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            ForceQuit.install();
            new Thread(args[0].equals("exit") ? () -> ForceQuit.exit(0) : ForceQuit::interrupt).start();
            hookRuns.await();
            ForceQuit.interrupt();
        }
    }

    @Test
    void aSecondInterruptKillsAProcessThatDoesNotStop() throws Exception {
        assertEquals(ForceQuit.EXIT_CODE, run("interrupt"));
    }

    @Test
    void anInterruptKillsAProcessThatIsAlreadyExiting() throws Exception {
        assertEquals(ForceQuit.EXIT_CODE, run("exit"));
    }

    private static int run(String how) throws Exception {
        String cp = Path.of(ForceQuit.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + File.pathSeparator + Path.of(Stuck.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", cp,
                Stuck.class.getName(), how).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertTrue(p.waitFor(30, TimeUnit.SECONDS), "the process is still running");
            return p.exitValue();
        } finally {
            p.destroyForcibly();
        }
    }
}
