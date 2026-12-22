package org.kendar.llm.harness.auth;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * The user a model call is made for, held in a {@link ThreadLocal} for the duration of a unit of work. A scope root
 * (a chat run, a flow task) sets it; every hop to another thread must be wrapped with {@link #wrap} so the scope is
 * captured on the submitting thread and restored on the worker. Not inheritable: an {@code InheritableThreadLocal}
 * does not cross the common {@code ForkJoinPool}. No scope (or a null principal) means no user: the global
 * credential only, never another user's.
 */
public final class CallerScope {
    private static final ThreadLocal<HarnessPrincipal> CURRENT = new ThreadLocal<>();

    private CallerScope() {
    }

    /** The user of the current thread's scope, or null when there is none. */
    public static HarnessPrincipal current() {
        return CURRENT.get();
    }

    /** Runs the work with {@code principal} as the current user, then restores whatever was there before. */
    public static <T> T call(HarnessPrincipal principal, Supplier<T> work) {
        HarnessPrincipal before = CURRENT.get();
        set(principal);
        try {
            return work.get();
        } finally {
            set(before);
        }
    }

    public static void run(HarnessPrincipal principal, Runnable work) {
        call(principal, () -> {
            work.run();
            return null;
        });
    }

    /** The runnable, running in the scope of the thread that calls this. */
    public static Runnable wrap(Runnable work) {
        HarnessPrincipal captured = CURRENT.get();
        return () -> run(captured, work);
    }

    public static <T> Supplier<T> wrap(Supplier<T> work) {
        HarnessPrincipal captured = CURRENT.get();
        return () -> call(captured, work);
    }

    public static <T> Callable<T> wrapCallable(Callable<T> work) {
        HarnessPrincipal captured = CURRENT.get();
        return () -> {
            HarnessPrincipal before = CURRENT.get();
            set(captured);
            try {
                return work.call();
            } finally {
                set(before);
            }
        };
    }

    private static void set(HarnessPrincipal p) {
        if (p == null) CURRENT.remove();
        else CURRENT.set(p);
    }
}
