package org.kendar.llm.web.commons.admin;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Periodically removes the users whose optional expiry has passed ({@link AdminApi#expireUsers}): the same path as the
 * admin delete, so containers, volumes, tarballs and backup records go too. Users without an expiry are never touched.
 * Single node: every instance of a multi-node deployment would run its own sweep (the delete is idempotent).
 */
public final class UserExpirySweep implements AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UserExpirySweep.class);

    private final AdminApi admin;
    private final ScheduledExecutorService scheduler;

    /**
     * @param admin         the admin API that removes the users
     * @param periodMinutes minutes between sweeps (the first runs after one period); at least 1
     */
    public UserExpirySweep(AdminApi admin, long periodMinutes) {
        this.admin = admin;
        long period = Math.max(1, periodMinutes);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "jllm-user-expiry-sweep");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::sweep, period, period, TimeUnit.MINUTES);
    }

    /** One sweep; never throws (a failing sweep must not stop the schedule). */
    void sweep() {
        try {
            var removed = admin.expireUsers(Instant.now());
            if (!removed.isEmpty()) log.info("Expiry sweep removed users: {}", removed);
        } catch (RuntimeException e) { // boundary: the schedule goes on
            log.warn("Expiry sweep failed: {}", e.toString());
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
