package org.kendar.llm.harness.llm;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Where a {@link FallbackModelClient} says that a call moved to another provider. The model calls of a turn run on the
 * calling thread, so the receiver is held in a {@link ThreadLocal} for the duration of the call; no receiver, no notice.
 */
public final class FallbackNotice {
    private static final ThreadLocal<Consumer<String>> CURRENT = new ThreadLocal<>();

    private FallbackNotice() {
    }

    /** Runs the work with {@code receiver} getting the name of each provider the chain moves to. */
    public static <T> T call(Consumer<String> receiver, Supplier<T> work) {
        Consumer<String> before = CURRENT.get();
        CURRENT.set(receiver);
        try {
            return work.get();
        } finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    static void moved(String provider) {
        Consumer<String> receiver = CURRENT.get();
        if (receiver != null) receiver.accept(provider);
    }
}
