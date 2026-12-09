package org.kendar.llm.audit.siem;

import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.audit.AuditVerification;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An {@link AuditStore} that writes to the real store first, then ships the same records to a {@link SiemSink} from a
 * background thread. A SIEM outage never fails or blocks {@code append} unless {@code blockOnFull} is set: a failed
 * batch is retried with exponential backoff (at most {@code maxAttempts}), then dropped and counted. Delivery is
 * at-least-once; this forwarder skips an id it already queued (last 50000) and each sink carries the record id (UUID v7) so the SIEM can de-duplicate the rest (Elastic uses it as the document id). Records already in the store when forwarding
 * starts are not sent.
 */
public final class ForwardingAuditStore implements AuditStore {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ForwardingAuditStore.class);

    /**
     * @param queueCapacity records waiting to be shipped
     * @param batchSize     records per send
     * @param maxAttempts   sends per batch before it is given up
     * @param initialBackoffMs first retry delay, doubled each time up to 30 s
     * @param blockOnFull   true: a full queue makes {@code append} wait; false: the record is dropped and counted
     */
    public record Options(int queueCapacity, int batchSize, int maxAttempts, long initialBackoffMs,
                          boolean blockOnFull) {
        public Options {
            if (queueCapacity < 1 || batchSize < 1 || maxAttempts < 1 || initialBackoffMs < 0)
                throw new IllegalArgumentException("invalid forwarding options");
        }

        public static Options defaults() {
            return new Options(10_000, 100, 5, 500, false);
        }
    }

    private final AuditStore delegate;
    private final SiemSink sink;
    private final Options options;
    private final BlockingQueue<AuditRecord> queue;
    private final AtomicLong forwarded = new AtomicLong();
    private final AtomicLong forwardFailures = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final Thread shipper;
    /** Ids recently queued, so the same record (same UUID v7) is never shipped twice by this forwarder. */
    private final java.util.Set<String> recent = java.util.Collections.newSetFromMap(
            new java.util.LinkedHashMap<String, Boolean>(1024, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) {
                    return size() > 50_000;
                }
            });
    private final AtomicLong duplicates = new AtomicLong();
    private volatile boolean closing;
    private volatile long lastWarn;

    public ForwardingAuditStore(AuditStore delegate, SiemSink sink, Options options) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.options = Objects.requireNonNull(options, "options");
        this.queue = new ArrayBlockingQueue<>(options.queueCapacity());
        this.shipper = new Thread(this::loop, "jllm-audit-siem");
        shipper.setDaemon(true);
        shipper.start();
    }

    @Override
    public void append(List<AuditRecord> records) {
        delegate.append(records);
        for (AuditRecord r : records) {
            boolean fresh;
            synchronized (recent) {
                fresh = recent.add(r.id());
            }
            if (!fresh) {
                duplicates.incrementAndGet();
                continue;
            }
            try {
                if (options.blockOnFull()) {
                    queue.put(r);
                } else if (!queue.offer(r)) {
                    dropped.incrementAndGet();
                    warn("SIEM queue full, record dropped");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void loop() {
        List<AuditRecord> batch = new ArrayList<>();
        while (true) {
            try {
                AuditRecord first = queue.poll(200, TimeUnit.MILLISECONDS);
                if (first == null) {
                    if (closing) return;
                    continue;
                }
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, options.batchSize() - 1);
                ship(List.copyOf(batch));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void ship(List<AuditRecord> batch) throws InterruptedException {
        long backoff = options.initialBackoffMs();
        for (int attempt = 1; ; attempt++) {
            try {
                sink.send(batch);
                forwarded.addAndGet(batch.size());
                return;
            } catch (Exception e) {
                if (attempt >= options.maxAttempts() || (closing && attempt > 1)) {
                    forwardFailures.addAndGet(batch.size());
                    warn("SIEM forward failed, " + batch.size() + " records given up: " + e.getMessage());
                    return;
                }
                Thread.sleep(backoff);
                backoff = Math.min(Math.max(backoff, 1) * 2, 30_000);
            }
        }
    }

    private void warn(String m) {
        long now = System.currentTimeMillis();
        if (now - lastWarn > 60_000) {
            lastWarn = now;
            log.warn(m);
        }
    }

    /** Records delivered to the SIEM. */
    public long forwarded() {
        return forwarded.get();
    }

    /** Records given up after the retries. */
    public long forwardFailures() {
        return forwardFailures.get();
    }

    /** Records skipped because their id was already forwarded. */
    public long duplicates() {
        return duplicates.get();
    }

    /** Records dropped because the queue was full. */
    public long dropped() {
        return dropped.get();
    }

    @Override
    public List<AuditRecord> query(AuditQuery q) {
        return delegate.query(q);
    }

    @Override
    public int purgeBefore(Instant cutoff) {
        return delegate.purgeBefore(cutoff);
    }

    @Override
    public AuditVerification verify() {
        return delegate.verify();
    }

    /** Failures of the underlying store only; see {@link #forwardFailures()} for the SIEM. */
    @Override
    public long failures() {
        return delegate.failures();
    }

    /** Ships what is queued (retries cut to one) and closes the sink; the underlying store stays open. */
    public void stop() {
        closing = true;
        try {
            shipper.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        shipper.interrupt();
        sink.close();
    }

    /** {@link #stop()}, then closes the underlying store. */
    @Override
    public void close() {
        stop();
        delegate.close();
    }
}
