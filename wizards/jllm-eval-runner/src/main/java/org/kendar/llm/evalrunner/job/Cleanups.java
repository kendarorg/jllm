package org.kendar.llm.evalrunner.job;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What a running step leaves behind when the job is stopped (its Docker containers and volumes). A step registers its
 * cleanup while it runs; the job worker runs every registered cleanup when the runner asks it to stop
 * ({@code <id>.stop}, every OS), and a shutdown hook runs them when the process is terminated by a signal.
 */
public final class Cleanups {

    private static final Set<Runnable> ACTIVE = new LinkedHashSet<>();
    private static boolean hooked;

    private Cleanups() {
    }

    /** Registers {@code cleanup} until the returned handle is closed. */
    public static synchronized Registration register(Runnable cleanup) {
        if (!hooked) {
            hooked = true;
            Runtime.getRuntime().addShutdownHook(new Thread(Cleanups::runAll, "cleanups"));
        }
        ACTIVE.add(cleanup);
        return () -> {
            synchronized (Cleanups.class) {
                ACTIVE.remove(cleanup);
            }
        };
    }

    /** Runs and forgets every registered cleanup (each one best effort). */
    public static void runAll() {
        List<Runnable> all;
        synchronized (Cleanups.class) {
            all = new ArrayList<>(ACTIVE);
            ACTIVE.clear();
        }
        for (Runnable r : all) {
            try {
                r.run();
            } catch (RuntimeException ignored) {
                // best effort: the next one still runs
            }
        }
    }

    /** The handle of a registered cleanup. */
    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        @Override
        void close();
    }
}
