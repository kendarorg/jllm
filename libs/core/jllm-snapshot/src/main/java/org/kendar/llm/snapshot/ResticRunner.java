package org.kendar.llm.snapshot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs restic: {@code command} (by default {@code restic}; any words, such as {@code docker exec -i <c> restic}) and the
 * arguments, with the given environment added, {@code stdin} fed to it and its output copied to {@code stdout}.
 */
public final class ResticRunner {

    /** Exit code and the end of the error output. */
    public record Result(int exitCode, String stderr) {
    }

    private static final int STDERR_LIMIT = 16 * 1024;

    private final List<String> command;
    private final Duration timeout;

    public ResticRunner(List<String> command, Duration timeout) {
        this.command = command == null || command.isEmpty() ? List.of("restic") : List.copyOf(command);
        this.timeout = timeout == null ? Duration.ofMinutes(30) : timeout;
    }

    public List<String> command() {
        return command;
    }

    public Result run(List<String> args, Map<String, String> env, InputStream stdin, OutputStream stdout)
            throws IOException {
        List<String> cmd = new ArrayList<>(command);
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().putAll(env);
        Process p = pb.start();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread errPump = Thread.ofPlatform().daemon().start(() -> pump(p.getErrorStream(), err, STDERR_LIMIT));
        Thread inPump = Thread.ofVirtual().start(() -> {
            try (OutputStream o = p.getOutputStream()) {
                if (stdin != null) stdin.transferTo(o);
            } catch (IOException e) {
                // the process ended early: its exit code tells
            }
        });
        IOException[] outFailure = new IOException[1];
        // read on its own thread: a restic that hangs with its output open must still hit the timeout
        Thread outPump = Thread.ofVirtual().start(() -> {
            try (InputStream out = p.getInputStream()) {
                out.transferTo(stdout != null ? stdout : OutputStream.nullOutputStream());
            } catch (IOException e) {
                outFailure[0] = e;
            }
        });
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new IOException("restic did not finish within " + timeout.toMinutes() + " minutes");
            }
            outPump.join();
            inPump.join();
            errPump.join();
            if (outFailure[0] != null) throw outFailure[0];
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
        return new Result(p.exitValue(), err.toString(java.nio.charset.StandardCharsets.UTF_8).strip());
    }

    private static void pump(InputStream in, ByteArrayOutputStream to, int limit) {
        byte[] buf = new byte[4096];
        try (in) {
            for (int r; (r = in.read(buf)) > 0; ) {
                synchronized (to) {
                    if (to.size() > limit) to.reset(); // keep the end, where the error is
                    to.write(buf, 0, r);
                }
            }
        } catch (IOException e) {
            // process gone
        }
    }
}
