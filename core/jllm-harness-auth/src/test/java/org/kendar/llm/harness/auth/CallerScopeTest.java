package org.kendar.llm.harness.auth;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CallerScopeTest {
    private static final HarnessPrincipal ANN = HarnessPrincipal.of("ann");
    private static final HarnessPrincipal BOB = HarnessPrincipal.of("bob");

    private static String id() {
        HarnessPrincipal p = CallerScope.current();
        return p == null ? null : p.id();
    }

    @Test
    void noScopeMeansNoUserAndTheScopeIsRestored() {
        assertNull(CallerScope.current());
        CallerScope.run(ANN, () -> {
            assertEquals("ann", id());
            CallerScope.run(BOB, () -> assertEquals("bob", id()));
            assertEquals("ann", id());
        });
        assertNull(CallerScope.current());
    }

    @Test
    void wrapCapturesOnSubmitAndRestoresOnTheWorker() throws Exception {
        var pool = Executors.newFixedThreadPool(1);
        try {
            CompletableFuture<String> viaFork = CallerScope.call(ANN,
                    () -> CompletableFuture.supplyAsync(CallerScope.wrap(CallerScopeTest::id)));
            assertEquals("ann", viaFork.get(5, TimeUnit.SECONDS));
            assertNull(CompletableFuture.supplyAsync(CallerScopeTest::id).get(5, TimeUnit.SECONDS),
                    "an unwrapped hop has no scope");

            var callable = CallerScope.call(BOB, () -> CallerScope.wrapCallable(CallerScopeTest::id));
            var runnable = CallerScope.call(ANN, () -> CallerScope.wrap((Runnable) () -> assertEquals("ann", id())));
            assertEquals("bob", pool.submit(callable).get(5, TimeUnit.SECONDS));
            pool.submit(runnable).get(5, TimeUnit.SECONDS);
            // the worker thread is clean after the task
            assertNull(pool.submit(CallerScopeTest::id).get(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }
}
