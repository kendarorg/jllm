package org.kendar.llm.evalrunner.docker;

import org.kendar.llm.evalrunner.Tools;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Child processes with captured output: the docker CLI, git and java on the host. Arguments are passed exactly as
 * given on every OS: on Windows each one is quoted for the command-line parser of the C runtime (docker, git and java
 * parse it that way), which {@link ProcessBuilder} does not do for embedded quotes.
 */
public final class Processes {

    private Processes() {
    }

    /** What a process wrote; {@code exit} null: killed after the timeout. */
    public record Result(Integer exit, byte[] out, byte[] err) {
        public String outText() {
            return new String(out, StandardCharsets.UTF_8);
        }

        public String errText() {
            return new String(err, StandardCharsets.UTF_8);
        }
    }

    /** Writes the standard input of a process; the stream is closed afterwards. */
    @FunctionalInterface
    public interface Input {
        void write(OutputStream in) throws IOException;
    }

    /**
     * Runs {@code command} and waits at most {@code timeout} (killed then, exit null).
     *
     * @param env the whole environment of the process (nothing is inherited)
     * @param dir working folder, null: the current one
     * @param in  standard input, null: none
     */
    public static Result run(List<String> command, Map<String, String> env, Path dir, Input in, Duration timeout)
            throws IOException, InterruptedException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Result r = stream(command, env, dir, in, out, timeout);
        return new Result(r.exit(), out.toByteArray(), r.err());
    }

    /**
     * {@link #run} with the standard output written to {@code out} as it comes (not held in memory); the result's
     * {@code out} is empty.
     */
    public static Result stream(List<String> command, Map<String, String> env, Path dir, Input in, OutputStream out,
                                Duration timeout) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(arguments(command, Tools.WINDOWS));
        if (dir != null) {
            builder.directory(dir.toFile());
        }
        builder.environment().clear();
        env.forEach((k, v) -> {
            if (k != null && v != null) {
                builder.environment().put(k, v);
            }
        });
        Process p = builder.start();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread outPump = pump(p.getInputStream(), out);
        Thread errPump = pump(p.getErrorStream(), err);
        Thread writer = new Thread(() -> {
            try (OutputStream stdin = p.getOutputStream()) {
                if (in != null) {
                    in.write(stdin);
                }
            } catch (IOException ignored) {
                // the process ended before reading everything: its exit code and stderr say why
            }
        }, "stdin-" + command.get(0));
        writer.setDaemon(true);
        writer.start();
        try {
            boolean done = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!done) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor(10, TimeUnit.SECONDS);
            }
            outPump.join(10_000);
            errPump.join(10_000);
            writer.join(1000);
            return new Result(done ? p.exitValue() : null, new byte[0], err.toByteArray());
        } catch (InterruptedException e) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            throw e;
        }
    }

    private static Thread pump(InputStream from, OutputStream to) {
        Thread t = new Thread(() -> {
            try (InputStream in = from) {
                byte[] buffer = new byte[65536];
                int n;
                while ((n = in.read(buffer)) >= 0) {
                    synchronized (to) {
                        to.write(buffer, 0, n);
                    }
                }
            } catch (IOException ignored) {
                // killed
            }
        }, "pump");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** The arguments for {@link ProcessBuilder}: on Windows every argument after the program quoted for the C runtime. */
    public static List<String> arguments(List<String> command, boolean windows) {
        if (!windows) {
            return command;
        }
        List<String> out = new ArrayList<>(command.size());
        out.add(command.get(0));
        for (int i = 1; i < command.size(); i++) {
            out.add(windowsQuote(command.get(i)));
        }
        return out;
    }

    /**
     * One argument as the Windows C runtime parses it back: unchanged when it holds no space, tab or quote; else in
     * quotes, with inner quotes and the backslashes before a quote escaped. {@link ProcessBuilder} keeps an argument
     * that starts and ends with a quote as it is.
     */
    static String windowsQuote(String arg) {
        if (!arg.isEmpty() && arg.chars().noneMatch(c -> c == ' ' || c == '\t' || c == '"' || c == '\n' || c == '\u000b')) {
            return arg;
        }
        StringBuilder b = new StringBuilder("\"");
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                b.append("\\".repeat(backslashes * 2 + 1)).append('"');
            } else {
                b.append("\\".repeat(backslashes)).append(c);
            }
            backslashes = 0;
        }
        b.append("\\".repeat(backslashes * 2)).append('"');
        return b.toString();
    }
}
