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
 */
public final class BackupScheduler implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BackupScheduler.class);

    private final BackupService service;
    private final CronExpression cron;
    private final BackupRequest request;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "jllm-backup-schedule");
        t.setDaemon(true);
        return t;
    });

    /** @throws IllegalArgumentException for an invalid cron expression */
    public BackupScheduler(BackupService service, String cron, BackupRequest request) {
        this.service = service;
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
        long delay = java.time.Duration.between(now, next).toMillis();
        timer.schedule(this::run, Math.max(1, delay), TimeUnit.MILLISECONDS);
        log.info("Next scheduled backup at {} ({})", next, ZoneId.systemDefault());
    }

    void run() {
        try {
            if (service.maintenance().active()) {
                log.info("Scheduled backup skipped: maintenance mode is on");
            } else {
                var info = service.backupToServer(request, "system", BackupService.PREFIX);
                log.info("Scheduled backup {} written ({} bytes)", info.id(), info.bytes());
            }
        } catch (java.io.IOException | RuntimeException e) { // boundary: the next run tries again
            log.error("Scheduled backup failed: {}", e.toString());
        } finally {
            scheduleNext();
        }
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
