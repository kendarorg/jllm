package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-process stand-in for the runner and its transport: no Docker, no process. A {@link Behavior} plays the runner
 * (the script) on its own thread and talks the wire protocol through {@link Runner}; the launcher plays the daemon (kill
 * by run id, container restart).
 */
final class FakeRunner implements RunnerLauncher {

    @FunctionalInterface
    interface Behavior {
        void run(Runner r) throws Exception;
    }

    /** The runner's side of one run. */
    static final class Runner {
        private final BlockingQueue<String> fromServer = new LinkedBlockingQueue<>();
        final BlockingQueue<RunnerChannel.Frame> toServer = new LinkedBlockingQueue<>();
        final AtomicInteger heartbeats = new AtomicInteger();
        final AtomicInteger resultsSeen = new AtomicInteger();
        final List<JsonNode> received = new CopyOnWriteArrayList<>();
        volatile JsonNode start;
        volatile String run;
        volatile String token;
        volatile long lastServerMessage = System.nanoTime();
        volatile boolean killed;
        private long lastHeartbeatSent = System.nanoTime();
        volatile boolean silenceExit;
        volatile boolean finished;
        Thread thread;
        long silenceMs = Long.MAX_VALUE;

        ObjectNode msg(String type) {
            ObjectNode m = Wire.message(type, run, token);
            return m;
        }

        void send(ObjectNode m) {
            sendRaw(Wire.line(m));
        }

        void sendRaw(String line) {
            toServer.add(new RunnerChannel.Frame(RunnerChannel.Kind.LINE, line));
        }

        void sendFrame(RunnerChannel.Frame f) {
            toServer.add(f);
        }

        /** The next server message, heartbeats counted; null when none arrived in time. Applies the dead-man switch. */
        JsonNode next(long waitMillis) throws InterruptedException {
            if ((System.nanoTime() - lastHeartbeatSent) / 1_000_000 >= 40) { // a live runner heartbeats on its own
                lastHeartbeatSent = System.nanoTime();
                heartbeat();
            }
            long end = System.nanoTime() + waitMillis * 1_000_000;
            while (true) {
                long left = (end - System.nanoTime()) / 1_000_000;
                if (left <= 0) break;
                String line = fromServer.poll(Math.min(left, 10), TimeUnit.MILLISECONDS);
                if (line == null) {
                    if ((System.nanoTime() - lastServerMessage) / 1_000_000 > silenceMs) {
                        silenceExit = true;
                        throw new InterruptedException("silence");
                    }
                    continue;
                }
                lastServerMessage = System.nanoTime();
                try {
                    JsonNode n = Wire.MAPPER.readTree(line);
                    received.add(n);
                    if ("heartbeat".equals(n.path("type").asText())) {
                        heartbeats.incrementAndGet();
                        continue;
                    }
                    if ("kill".equals(n.path("type").asText())) {
                        killed = true;
                    }
                    return n;
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
            return null;
        }

        /** Sends {@code call n} and waits for its result, resending every {@code resendMs}, as the real runner does. */
        JsonNode call(int n, String tool, String argsJson, long resendMs, long totalMs) throws Exception {
            long end = System.nanoTime() + totalMs * 1_000_000;
            while (System.nanoTime() < end) {
                ObjectNode c = msg("call");
                c.put("n", n);
                c.put("tool", tool);
                c.set("args", Wire.MAPPER.readTree(argsJson));
                send(c);
                long until = System.nanoTime() + resendMs * 1_000_000;
                while (System.nanoTime() < until) {
                    JsonNode m = next(10);
                    if (m == null) continue;
                    if ("result".equals(m.path("type").asText()) && m.path("n").asInt() == n) {
                        resultsSeen.incrementAndGet();
                        return m;
                    }
                    if ("kill".equals(m.path("type").asText())) throw new InterruptedException("killed");
                }
            }
            throw new IllegalStateException("no result for call " + n);
        }

        JsonNode call(int n, String tool, String argsJson) throws Exception {
            return call(n, tool, argsJson, 5_000, 20_000);
        }

        void done(boolean ok, String value, String console, String error) {
            ObjectNode d = msg("done");
            d.put("ok", ok);
            if (value != null) d.put("value", value);
            if (error != null) d.put("error", error);
            d.put("console", console == null ? "" : console);
            d.put("consoleTruncated", false);
            send(d);
            finished = true;
        }

        void heartbeat() {
            ObjectNode h = msg("heartbeat");
            h.put("seq", 0);
            h.put("state", "running");
            send(h);
        }
    }

    private final Behavior behavior;
    final List<Runner> runners = new CopyOnWriteArrayList<>();
    final List<String> kills = new CopyOnWriteArrayList<>();
    final AtomicInteger restarts = new AtomicInteger();
    final AtomicInteger opens = new AtomicInteger();
    volatile IOException openFailure;
    /** When false the daemon "does not answer": the runner is not stopped by {@link #kill}. */
    volatile boolean killWorks = true;
    volatile long silenceMs = Long.MAX_VALUE;

    FakeRunner(Behavior behavior) {
        this.behavior = behavior;
    }

    @Override
    public RunnerChannel open(String chatId, String runId, int maxLineBytes) throws IOException {
        opens.incrementAndGet();
        if (openFailure != null) throw openFailure;
        Runner r = new Runner();
        r.silenceMs = silenceMs;
        runners.add(r);
        r.thread = Thread.ofPlatform().daemon().name("fake-runner").start(() -> {
            try {
                String first = r.fromServer.poll(5, TimeUnit.SECONDS);
                if (first == null) return;
                r.start = Wire.MAPPER.readTree(first);
                r.run = r.start.path("run").asText();
                r.token = r.start.path("token").asText();
                r.lastServerMessage = System.nanoTime();
                behavior.run(r);
            } catch (InterruptedException e) {
                // killed or self-exited
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                if (!r.finished) r.toServer.add(RunnerChannel.Frame.EOF);
            }
        });
        return new RunnerChannel() {
            @Override
            public void send(String line) throws IOException {
                if (!r.thread.isAlive()) throw new IOException("closed");
                r.fromServer.add(line);
            }

            @Override
            public Frame read(long waitMillis) throws InterruptedException {
                Frame f = r.toServer.poll(waitMillis, TimeUnit.MILLISECONDS);
                return f == null ? Frame.NONE : f;
            }

            @Override
            public void close() {
                r.thread.interrupt();
            }
        };
    }

    @Override
    public boolean kill(String chatId, String runId, Duration wait) {
        kills.add(runId);
        if (!killWorks) return false;
        for (Runner r : runners) {
            if (runId.equals(r.run)) r.thread.interrupt();
        }
        return true;
    }

    @Override
    public void restartContainer(String chatId) {
        restarts.incrementAndGet();
        for (Runner r : runners) r.thread.interrupt();
    }
}
