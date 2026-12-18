package org.kendar.llm.audit.siem;

import org.kendar.llm.harness.audit.AuditHead;
import org.kendar.llm.harness.audit.AuditQuery;
import org.kendar.llm.harness.audit.AuditRecord;
import org.kendar.llm.harness.audit.AuditVerification;
import org.kendar.llm.harness.audit.SequencedAuditStore;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link SequencedAuditStore} that writes to the real store and ships its records to a {@link SiemSink} from a
 * background thread. The store is the outbox: the thread reads the records after the sink's delivery cursor (a row of
 * the store, named after the sink), sends them and moves the cursor with a compare and set. Nothing is kept in memory,
 * so a SIEM outage or a restart loses nothing: a failed send is retried for ever (exponential backoff up to
 * {@value #MAX_BACKOFF_MS} ms) and the next start resumes from the cursor. Several servers on one database run one
 * shipper each on the same cursor: when two send the same batch, one moves the cursor and the other goes on from there.
 * Delivery is therefore at-least-once; each sink carries the record id (UUID v7) so the SIEM can de-duplicate (Elastic
 * uses it as the document id). Retention of the store keeps every record the cursor has not passed.
 */
public final class ForwardingAuditStore implements SequencedAuditStore {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ForwardingAuditStore.class);

    /** Longest wait between two failed sends. */
    public static final long MAX_BACKOFF_MS = 30_000;

    /** Where a new cursor starts. */
    public enum Start {
        /** After the newest record: what the store already holds is not sent. */
        TAIL,
        /** Before the oldest record: everything the store holds is sent. */
        BEGINNING
    }

    /**
     * @param batchSize records per send
     * @param backoffMs first retry delay after a failed send, doubled each time up to {@value #MAX_BACKOFF_MS} ms
     * @param pollMs    wait between two reads when nothing is pending (records of other servers are seen at the
     *                  next read; those of this one wake the shipper at once)
     * @param start     where the cursor starts when the sink has none yet
     */
    public record Options(int batchSize, long backoffMs, long pollMs, Start start) {
        public Options {
            Objects.requireNonNull(start, "start");
            if (batchSize < 1 || backoffMs < 0 || pollMs < 1)
                throw new IllegalArgumentException("invalid forwarding options");
        }

        public static Options defaults() {
            return new Options(100, 500, 1_000, Start.TAIL);
        }
    }

    private final SequencedAuditStore delegate;
    private final String name;
    private final SiemSink sink;
    private final Options options;
    private final AtomicLong forwarded = new AtomicLong();
    private final AtomicLong sendFailures = new AtomicLong();
    private final Object wake = new Object();
    private final Thread shipper;
    private boolean signalled; // guarded by wake
    private volatile boolean closing;
    private volatile long lastWarn;

    /**
     * Creates the cursor of {@code name} when missing ({@link Options#start()}) and starts the shipper.
     *
     * @param name the cursor name; servers shipping to the same SIEM use the same name
     */
    public ForwardingAuditStore(SequencedAuditStore delegate, String name, SiemSink sink, Options options) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.name = Objects.requireNonNull(name, "name");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.options = Objects.requireNonNull(options, "options");
        delegate.initCursor(name, options.start() == Start.TAIL ? delegate.lastSeq() : 0);
        this.shipper = new Thread(this::loop, "jllm-audit-siem-" + name);
        shipper.setDaemon(true);
        shipper.start();
    }

    @Override
    public void append(List<AuditRecord> records) {
        delegate.append(records);
        signal();
    }

    private void signal() {
        synchronized (wake) {
            signalled = true;
            wake.notifyAll();
        }
    }

    /** Waits up to {@code ms} or until signalled or closing; false when the thread was interrupted. */
    private boolean pause(long ms) {
        synchronized (wake) {
            long end = System.currentTimeMillis() + ms;
            try {
                while (!signalled && !closing) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) break;
                    wake.wait(left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            signalled = false;
        }
        return !Thread.currentThread().isInterrupted();
    }

    private void loop() {
        long backoff = options.backoffMs();
        while (!Thread.currentThread().isInterrupted()) {
            List<SequencedRecord> batch;
            long at;
            try {
                at = delegate.cursor(name).map(Cursor::seq).orElse(-1L);
                if (at < 0) { // removed meanwhile (by hand): start again as configured
                    delegate.initCursor(name, options.start() == Start.TAIL ? delegate.lastSeq() : 0);
                    continue;
                }
                batch = delegate.readAfter(at, options.batchSize());
            } catch (RuntimeException e) { // the database is unreachable: try again later
                warn("SIEM forwarding cannot read the audit store: " + e);
                if (closing || !pause(backoff)) return;
                backoff = next(backoff);
                continue;
            }
            if (batch.isEmpty()) {
                if (closing || !pause(options.pollMs())) return;
                continue;
            }
            try {
                sink.send(batch.stream().map(SequencedRecord::record).toList());
            } catch (Exception e) {
                sendFailures.incrementAndGet();
                warn("SIEM forward failed (" + batch.size() + " records from seq " + batch.get(0).seq()
                        + " kept for the next attempt): " + e.getMessage());
                if (closing || !pause(backoff)) return;
                backoff = next(backoff);
                continue;
            }
            backoff = options.backoffMs();
            try {
                // false: another server delivered and moved the cursor; the next read starts from its position
                if (delegate.advanceCursor(name, at, batch.get(batch.size() - 1).seq())) {
                    forwarded.addAndGet(batch.size());
                }
            } catch (RuntimeException e) { // sent but not recorded: sent again later, the SIEM de-duplicates
                warn("SIEM forwarding cannot move its cursor: " + e);
                if (closing || !pause(backoff)) return;
                backoff = next(backoff);
            }
        }
    }

    private static long next(long backoff) {
        return Math.min(Math.max(backoff, 1) * 2, MAX_BACKOFF_MS);
    }

    private void warn(String m) {
        long now = System.currentTimeMillis();
        if (now - lastWarn > 60_000) {
            lastWarn = now;
            log.warn(m);
        }
    }

    /** The cursor name of this forwarder. */
    public String name() {
        return name;
    }

    /** Records this server delivered and recorded in the cursor. */
    public long forwarded() {
        return forwarded.get();
    }

    /** Sends that failed (each is retried). */
    public long sendFailures() {
        return sendFailures.get();
    }

    /** Records not yet delivered: the newest {@code seq} minus the cursor. */
    public long pending() {
        long at = delegate.cursor(name).map(Cursor::seq).orElse(0L);
        return Math.max(0, delegate.lastSeq() - at);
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

    @Override
    public Optional<AuditHead> head() {
        return delegate.head();
    }

    /** Failures of the underlying store only; see {@link #sendFailures()} for the SIEM. */
    @Override
    public long failures() {
        return delegate.failures();
    }

    @Override
    public List<SequencedRecord> readAfter(long seq, int limit) {
        return delegate.readAfter(seq, limit);
    }

    @Override
    public long lastSeq() {
        return delegate.lastSeq();
    }

    @Override
    public Optional<Cursor> cursor(String sink) {
        return delegate.cursor(sink);
    }

    @Override
    public void initCursor(String sink, long seq) {
        delegate.initCursor(sink, seq);
    }

    @Override
    public boolean advanceCursor(String sink, long expected, long to) {
        return delegate.advanceCursor(sink, expected, to);
    }

    @Override
    public List<Cursor> cursors() {
        return delegate.cursors();
    }

    /**
     * Ships what is pending while the sink accepts it (a failed send ends it at once: the records stay in the store
     * for the next start), at most 10 s, then closes the sink; the underlying store stays open.
     */
    public void stop() {
        closing = true;
        signal();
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
