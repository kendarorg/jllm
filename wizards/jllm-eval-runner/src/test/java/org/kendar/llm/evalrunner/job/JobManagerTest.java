package org.kendar.llm.evalrunner.job;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.RunnerException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Jobs run in real detached worker processes. */
class JobManagerTest {

    @TempDir
    Path dir;

    /** The command a test job runs: prints its variable, sleeps the given seconds, exits with the given code. */
    public static final class Child {
        public static void main(String[] args) throws InterruptedException {
            System.out.println("hello " + System.getenv("RUNNER_TEST_VAR") + " é");
            System.out.flush();
            Thread.sleep(Long.parseLong(args[0]) * 1000);
            System.exit(args.length > 1 ? Integer.parseInt(args[1]) : 0);
        }
    }

    private JobFile job(String name, String... args) {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Child.class.getName()));
        command.addAll(List.of(args));
        return new JobFile(null, "exec", name, name, "child " + String.join(" ", args), dir.toString(), dir.toString(),
                null, command, 0);
    }

    private static Map<String, String> env(String value) {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.put("RUNNER_TEST_VAR", value);
        return env;
    }

    private static void waitEnd(JobManager jobs) throws InterruptedException {
        for (int i = 0; i < 600 && jobs.running(); i++) {
            Thread.sleep(100);
        }
    }

    private static void waitStarted(JobManager jobs, String id) throws InterruptedException {
        for (int i = 0; i < 100 && !jobs.log(id, 0).text().contains("hello"); i++) {
            Thread.sleep(100);
        }
    }

    @Test
    void runsAJobInAWorkerAndKeepsItsRecord() throws InterruptedException {
        JobManager jobs = new JobManager(dir, Clock.systemUTC());
        JobManager.Info started = jobs.start(job("t", "0", "3"), env("world"));
        assertEquals(JobManager.State.RUNNING, started.state());
        waitEnd(jobs);
        JobManager.Info done = jobs.current();
        assertEquals(JobManager.State.FAILED, done.state());
        assertEquals(3, done.exitCode());
        String log = jobs.log(started.id(), 0).text();
        assertTrue(log.contains("hello world"), log.replace("\0", "<NUL>").replace("\r", "<CR>"));
        assertTrue(log.contains("exit code 3"), log);
        assertTrue(jobs.log(started.id(), 0).done());
        assertFalse(Files.exists(dir.resolve(started.id() + ".pid")));
        assertEquals(1, new JobManager(dir, Clock.systemUTC()).history().size());
    }

    @Test
    void oneAtATimeAndARestartedRunnerFindsTheJob() throws InterruptedException {
        JobManager jobs = new JobManager(dir, Clock.systemUTC());
        JobManager.Info started = jobs.start(job("a", "60"), env("x"));
        waitStarted(jobs, started.id());
        RunnerException busy = assertThrows(RunnerException.class, () -> jobs.start(job("b", "0"), env("y")));
        assertEquals(409, busy.status());

        // the runner stops and starts again: the job is still running and is the current one
        JobManager restarted = new JobManager(dir, Clock.systemUTC());
        assertTrue(restarted.running());
        assertEquals(started.id(), restarted.current().id());
        assertFalse(restarted.log(started.id(), 0).done());

        JobManager.Info stopped = restarted.stop();
        assertEquals(JobManager.State.STOPPED, stopped.state());
        assertFalse(restarted.running());
        assertFalse(Files.exists(dir.resolve(started.id() + ".pid")));
        waitEnd(restarted);
        assertEquals(JobManager.State.SUCCEEDED, waitFor(restarted, restarted.start(job("b", "0"), env("y"))).state());
    }

    private static JobManager.Info waitFor(JobManager jobs, JobManager.Info started) throws InterruptedException {
        waitEnd(jobs);
        return jobs.history().stream().filter(i -> i.id().equals(started.id())).findFirst().orElseThrow();
    }

    /** A step that registers a cleanup (it writes its marker file), then waits a minute. */
    public static final class CleanupStep implements JobManager.Step {
        @Override
        public String name() {
            return "cleanup-step";
        }

        @Override
        public int run(JobManager.JobContext job, List<String> args, Map<String, String> env) throws Exception {
            Path marker = Path.of(args.get(0));
            try (Cleanups.Registration r = Cleanups.register(() -> {
                try {
                    Files.writeString(marker, "cleaned");
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            })) {
                job.log("hello step");
                Thread.sleep(60_000);
            }
            return 0;
        }
    }

    @Test
    void stopRunsTheCleanupsOfTheRunningStepBeforeTheWorkerEnds() throws InterruptedException, IOException {
        Path marker = dir.resolve("marker.txt");
        JobManager jobs = new JobManager(dir, Clock.systemUTC());
        JobManager.Info started = jobs.start(new JobFile(null, "step", "s", "s", "step", dir.toString(), dir.toString(), null,
                List.of(CleanupStep.class.getName(), marker.toString()), 0), env("x"));
        waitStarted(jobs, started.id());
        long t0 = System.nanoTime();
        JobManager.Info stopped = jobs.stop();
        long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
        assertEquals(JobManager.State.STOPPED, stopped.state());
        assertEquals("cleaned", Files.readString(marker));
        assertTrue(seconds < JobManager.STOP_WAIT_SECONDS, "the worker ended by itself, not killed after the wait: " + seconds + " s");
        String log = jobs.log(started.id(), 0).text();
        assertTrue(log.contains("stop requested: removing the job's containers"), log);
        assertFalse(Files.exists(dir.resolve(started.id() + JobManager.STOP_SUFFIX)));
        assertFalse(Files.exists(dir.resolve(started.id() + ".pid")));
        assertFalse(jobs.running());
    }

    @Test
    void stalePidFilesAreRemovedAtStartup() throws IOException {
        String id = "20261217-101010-gone";
        Files.writeString(dir.resolve(id + ".job.json"), "{\"id\":\"" + id + "\",\"kind\":\"exec\",\"bench\":\"gone\","
                + "\"title\":\"Gone\",\"display\":\"x\",\"repo\":\".\",\"workdir\":\".\",\"startedAt\":1}");
        Files.writeString(dir.resolve(id + ".log"), "x\n");
        Files.writeString(dir.resolve(id + ".pid"), Long.MAX_VALUE / 2 + " 0", StandardCharsets.UTF_8);
        JobManager jobs = new JobManager(dir, Clock.systemUTC());
        assertFalse(Files.exists(dir.resolve(id + ".pid")));
        assertFalse(jobs.running());
        JobManager.Info record = jobs.history().get(0);
        assertEquals(JobManager.State.FAILED, record.state());
        assertTrue(jobs.log(id, 0).text().contains("without a record"));
    }

    @Test
    void logIdsAreChecked() {
        JobManager jobs = new JobManager(dir, Clock.systemUTC());
        assertThrows(RunnerException.class, () -> jobs.log("../x", 0));
        assertThrows(RunnerException.class, () -> jobs.log("20261217-101010-none", 0));
    }

    @Test
    void utf8IsNeverCut() {
        byte[] bytes = "aé€😀".getBytes(StandardCharsets.UTF_8); // 1 + 2 + 3 + 4 bytes
        assertEquals(10, JobManager.wholeUtf8(bytes, 10));
        assertEquals(6, JobManager.wholeUtf8(bytes, 9));
        assertEquals(6, JobManager.wholeUtf8(bytes, 7));
        assertEquals(3, JobManager.wholeUtf8(bytes, 5));
        assertEquals(1, JobManager.wholeUtf8(bytes, 2));
    }
}
