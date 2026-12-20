package org.kendar.llm.dockerjs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A {@link RunnerChannel} over a process: a reader thread cuts stdout into lines of at most {@code maxLineBytes} (a
 * longer one is dropped, never buffered whole) and a writer thread feeds stdin, so a runner that stops reading cannot
 * block the engine. Both queues are bounded.
 */
final class ProcessChannel implements RunnerChannel {

    private static final int QUEUE = 256;

    private final Process process;
    private final Runnable onClose;
    private final BlockingQueue<Frame> in = new ArrayBlockingQueue<>(QUEUE);
    private final BlockingQueue<byte[]> out = new ArrayBlockingQueue<>(QUEUE);
    private final Thread reader;
    private final Thread writer;
    private volatile boolean closed;
    private final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();

    ProcessChannel(Process process, int maxLineBytes, Runnable onClose) {
        this.process = process;
        this.onClose = onClose;
        this.reader = Thread.ofPlatform().daemon().name("dockerjs-reader").start(() -> pump(maxLineBytes));
        this.writer = Thread.ofPlatform().daemon().name("dockerjs-writer").start(this::drain);
    }

    private void pump(int max) {
        try (InputStream is = new java.io.BufferedInputStream(process.getInputStream(), 8192)) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = is.read()) >= 0) {
                if (b == '\n') {
                    if (line.size() > 0) in.put(new Frame(Kind.LINE, line.toString(StandardCharsets.UTF_8)));
                    line.reset();
                } else {
                    if (line.size() >= max) { // never buffered past the cap: the channel is over
                        in.put(Frame.OVERSIZED);
                        return;
                    }
                    line.write(b);
                }
            }
        } catch (IOException e) {
            // the process was killed or the exec was lost: the same as the end of its output
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            in.put(Frame.EOF);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void drain() {
        try (OutputStream os = process.getOutputStream()) {
            while (!closed) {
                byte[] b = out.poll(200, TimeUnit.MILLISECONDS);
                if (b == null) continue;
                os.write(b);
                os.flush();
            }
        } catch (IOException e) {
            closed = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void send(String line) throws IOException {
        if (closed) throw new IOException("The runner channel is closed");
        byte[] b = (line + "\n").getBytes(StandardCharsets.UTF_8);
        if (!out.offer(b)) throw new IOException("The runner does not read its input");
    }

    @Override
    public Frame read(long waitMillis) throws InterruptedException {
        Frame f = waitMillis <= 0 ? in.poll() : in.poll(waitMillis, TimeUnit.MILLISECONDS);
        return f == null ? Frame.NONE : f;
    }

    @Override
    public void close() {
        // once only, and even after the writer marked the channel closed on a broken pipe: the exec must be released
        if (!released.compareAndSet(false, true)) return;
        closed = true;
        process.destroyForcibly();
        reader.interrupt();
        writer.interrupt();
        onClose.run();
    }
}
