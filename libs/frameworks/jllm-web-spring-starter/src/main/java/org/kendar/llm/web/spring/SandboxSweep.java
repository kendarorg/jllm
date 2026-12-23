package org.kendar.llm.web.spring;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.HarnessIdentity;
import org.kendar.llm.web.commons.HarnessFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Runs {@link HarnessFactory#sweepContainers} once the application is up, then every {@code minutes} (0: only at
 * start). Each docker host is swept by one leader node of the cluster per period.
 */
class SandboxSweep implements AutoCloseable {

    private final AgentHarness harness;
    private final HarnessIdentity identity;
    private final Predicate<String> userExists;
    private final int minutes;
    private volatile ScheduledExecutorService timer;

    SandboxSweep(AgentHarness harness, HarnessIdentity identity, Predicate<String> userExists, int minutes) {
        this.harness = harness;
        this.identity = identity;
        this.userExists = userExists;
        this.minutes = minutes;
    }

    @EventListener(ApplicationReadyEvent.class)
    void sweep() {
        HarnessFactory.sweepContainers(harness, identity, userExists);
        if (minutes <= 0 || timer != null) return;
        ScheduledExecutorService t = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread th = new Thread(r, "jllm-sandbox-host-sweep");
            th.setDaemon(true);
            return th;
        });
        t.scheduleWithFixedDelay(() -> HarnessFactory.sweepContainers(harness, identity, userExists), minutes, minutes,
                TimeUnit.MINUTES);
        timer = t;
    }

    @Override
    public void close() {
        ScheduledExecutorService t = timer;
        if (t != null) t.shutdownNow();
    }
}
