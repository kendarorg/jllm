package org.kendar.llm.web.commons.admin;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Periodically removes the users whose optional expiry has passed ({@link AdminApi#expireUsers}): the same path as the
 * admin delete, so containers, volumes, snapshots and backup records go too. Users without an expiry are never touched.
 * Every node schedules it; one node per period runs it ({@link org.kendar.llm.cluster.Cluster#runAsLeader}).
 */
public final class UserExpirySweep implements AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UserExpirySweep.class);

    private final AdminApi admin;
    private final org.kendar.llm.cluster.Cluster cluster;
    private final java.time.Duration hold;
    private final ScheduledExecutorService scheduler;

    /**
     * @param admin         the admin API that removes the users
     * @param periodMinutes minutes between sweeps (the first runs after one period); at least 1
     * @param cluster       elects the node that sweeps in a period
     */
    public UserExpirySweep(AdminApi admin, long periodMinutes, org.kendar.llm.cluster.Cluster cluster) {
        this.admin = admin;
        this.cluster = cluster;
        long period = Math.max(1, periodMinutes);
        this.hold = java.time.Duration.ofMinutes(period).multipliedBy(9).dividedBy(10);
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
            cluster.runAsLeader("user-expiry", hold, () -> {
                var removed = admin.expireUsers(Instant.now());
                if (!removed.isEmpty()) log.info("Expiry sweep removed users: {}", removed);
            });
        } catch (RuntimeException e) { // boundary: the schedule goes on
            log.warn("Expiry sweep failed: {}", e.toString());
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
