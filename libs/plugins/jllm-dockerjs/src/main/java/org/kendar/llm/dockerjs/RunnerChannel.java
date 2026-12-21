package org.kendar.llm.dockerjs;

import java.io.IOException;

/**
 * The line channel to one runner process: JSON lines out (the runner's stdin) and in (its stdout). The transport is an
 * interface so the engine is tested with a fake runner and no Docker.
 */
public interface RunnerChannel extends AutoCloseable {

    /** What {@link #read} found. */
    enum Kind {
        /** A complete line. */
        LINE,
        /** Nothing arrived within the wait. */
        NONE,
        /** A line longer than the cap: it was not kept; the channel is useless afterwards. */
        OVERSIZED,
        /** The runner's output ended (the process exited or the exec was lost). */
        EOF
    }

    record Frame(Kind kind, String line) {
        static final Frame NONE = new Frame(Kind.NONE, null);
        static final Frame OVERSIZED = new Frame(Kind.OVERSIZED, null);
        static final Frame EOF = new Frame(Kind.EOF, null);
    }

    /**
     * Queues one line (no line break in it) for the runner. Never blocks on a runner that does not read.
     *
     * @throws IOException when the channel is closed or the runner does not take its input
     */
    void send(String line) throws IOException;

    /** The next line from the runner, waiting at most {@code waitMillis}. */
    Frame read(long waitMillis) throws InterruptedException;

    /** Ends the local side: kills the local process, which closes the runner's stdin (an implicit kill for it). */
    @Override
    void close();
}
