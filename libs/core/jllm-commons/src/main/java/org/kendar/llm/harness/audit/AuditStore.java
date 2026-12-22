package org.kendar.llm.harness.audit;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Where audit records are kept: append-only, chained by hashes ({@link AuditChain}) so an edited or removed record in
 * the middle is detected by {@link #verify()}. Records leave the store only through {@link #purgeBefore} (retention).
 */
public interface AuditStore extends AutoCloseable {

    /**
     * Appends the records in order, durably (one flush or transaction per call).
     *
     * @throws AuditWriteException when they could not be written; they are counted in {@link #failures()} before
     */
    void append(List<AuditRecord> records);

    /** The newest record of the chain; empty when the store holds none. */
    Optional<AuditHead> head();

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
     * record left after a purge is the start of the chain. Each {@link AuditHead#ANCHOR} record is checked against the
     * record it names, when that one was not purged: a mismatch means the chain was rewritten from there on.
     */
    AuditVerification verify();

    /** Records whose append failed since the start. */
    long failures();

    @Override
    void close();
}
