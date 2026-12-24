package org.kendar.llm.commons;

import sun.misc.Signal;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ctrl+C for a process started from a terminal: the first one stops it in order (the shutdown hooks run), the next one
 * kills it at once. Without this the JVM ignores every Ctrl+C after the first, however long the hooks take.
 */
public final class ForceQuit {
    /** The usual exit code of a process ended by Ctrl+C (128 + SIGINT). */
    public static final int EXIT_CODE = 130;
    private static final AtomicBoolean STOPPING = new AtomicBoolean();

    private ForceQuit() {
    }

    /** Takes over Ctrl+C. Call it after any library that sets its own handler. */
    public static void install() {
        try {
            Signal.handle(new Signal("INT"), s -> interrupt());
        } catch (IllegalArgumentException e) { // the JVM was started with -Xrs: Ctrl+C is not ours to handle
            System.err.println("warning: Ctrl+C handling unavailable: " + e.getMessage());
        }
    }

    /** One Ctrl+C: starts the ordered stop, or kills the process when one is already under way. */
    public static void interrupt() {
        if (!STOPPING.compareAndSet(false, true)) Runtime.getRuntime().halt(EXIT_CODE);
        System.err.println("Stopping... (Ctrl+C again kills the process)");
        System.exit(EXIT_CODE);
    }

    /** Ends the process in order, like {@link System#exit}; a Ctrl+C from now on kills it. */
    public static void exit(int code) {
        STOPPING.set(true);
        System.exit(code);
    }
}
