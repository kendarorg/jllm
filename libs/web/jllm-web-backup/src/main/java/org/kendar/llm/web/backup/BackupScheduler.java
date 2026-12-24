package org.kendar.llm.web.backup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.support.CronExpression;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * {@code jllm.backup.schedule}: a Spring cron expression (second minute hour day-of-month month day-of-week, server
 * time). Each run writes a backup into {@code jllm.backup.dir} and drops the oldest beyond {@code jllm.backup.keep}.
 * A run is skipped while the maintenance mode is on (a restore is running or an administrator is working).
 * Every node schedules it; one node per run writes the backup ({@link org.kendar.llm.cluster.Cluster#runAsLeader}), so
 * with several nodes {@code jllm.backup.dir} must be storage every node mounts, or each node keeps only the backups it
 * happened to write.
 */
public final class BackupScheduler implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BackupScheduler.class);

    private final BackupService service;
    private final CronExpression cron;
    private final BackupRequest request;
    private final org.kendar.llm.cluster.Cluster cluster;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "jllm-backup-schedule");
        t.setDaemon(true);
        return t;
    });

    /** @throws IllegalArgumentException for an invalid cron expression */
    public BackupScheduler(BackupService service, String cron, BackupRequest request,
                           org.kendar.llm.cluster.Cluster cluster) {
        this.service = service;
        this.cluster = cluster;
        this.cron = CronExpression.parse(cron);
        this.request = request;
    }

    public void start() {
        scheduleNext();
    }

    private void scheduleNext() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = cron.next(now);
        if (next == null) return;
        long delay = elapsed(now, next).toMillis();
        timer.schedule(this::run, Math.max(1, delay), TimeUnit.MILLISECONDS);
        log.info("Next scheduled backup at {} ({})", next, ZoneId.systemDefault());
    }

    /** The real time between two server times: an hour more or less than the clock shows across a daylight saving change. */
    private static java.time.Duration elapsed(LocalDateTime from, LocalDateTime to) {
        ZoneId zone = ZoneId.systemDefault();
        return java.time.Duration.between(from.atZone(zone), to.atZone(zone));
    }

    void run() {
        try {
            if (service.maintenance().active()) {
                log.info("Scheduled backup skipped: maintenance mode is on");
            } else {
                boolean ran = cluster.runAsLeader("backup", hold(), () -> {
                    try {
                        var info = service.backupToServer(request, "system", BackupService.PREFIX);
                        log.info("Scheduled backup {} written ({} bytes)", info.id(), info.bytes());
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                if (!ran) log.info("Scheduled backup written by another node");
            }
        } catch (RuntimeException e) { // boundary: the next run tries again
            log.error("Scheduled backup failed: {}", e.toString());
        } finally {
            scheduleNext();
        }
    }

    /** Most of the time until the next run: the nodes whose timers fire a little later skip this one. */
    private java.time.Duration hold() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime next = cron.next(now);
        java.time.Duration gap = next == null ? java.time.Duration.ofHours(1) : elapsed(now, next);
        java.time.Duration hold = gap.multipliedBy(9).dividedBy(10);
        return hold.compareTo(java.time.Duration.ofSeconds(1)) < 0 ? java.time.Duration.ofSeconds(1) : hold;
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
