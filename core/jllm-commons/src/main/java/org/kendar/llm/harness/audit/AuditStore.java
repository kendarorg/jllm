package org.kendar.llm.harness.audit;

import java.time.Instant;
import java.util.List;

/**
 * Where audit records are kept: append-only, chained by hashes ({@link AuditChain}) so an edited or removed record in
 * the middle is detected by {@link #verify()}. Records leave the store only through {@link #purgeBefore} (retention).
 */
public interface AuditStore extends AutoCloseable {

    /**
     * Appends the records in order, durably (one flush or transaction per call). Never throws to the caller: a
     * failure is logged and counted in {@link #failures()}.
     */
    void append(List<AuditRecord> records);

    /** A page of records matching the query, newest first. */
    List<AuditRecord> query(AuditQuery q);

    /**
     * Removes the records older than {@code cutoff} (retention). A store that removes whole units (a file per day)
     * keeps a unit that still holds a newer record.
     *
     * @return records removed
     */
    int purgeBefore(Instant cutoff);

    /**
     * Walks every record from the oldest and checks that each one carries the hash of the one before. The oldest
     * record left after a purge is the start of the chain.
     */
    AuditVerification verify();

    /** Appends that failed since the start. */
    long failures();

    @Override
    void close();
}
